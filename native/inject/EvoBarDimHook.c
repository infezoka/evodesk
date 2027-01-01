// EvoBarDimHook - нативный хук для com.android.systemui (arm32/arm64):
// затемняет верхнюю/нижнюю системные полосы SeresSystemUI вместе с экраном.
//
// Окна TopCarSystemBar/BottomCarSystemBar лежат выше TYPE_APPLICATION_OVERLAY,
// поэтому обычный overlay EvoDeck их не закрывает. Хук читает
// /data/local/tmp/evodeck/bar.dim (off | 1..99) и ставит alpha = 1 - p/100
// окнам с этими title через WindowManagerGlobal.mViews + updateViewLayout.
// Файл открывается один раз в конструкторе (во время инъекции, пока SELinux
// permissive), дальше читается через pread по тому же fd.
//
// SystemUI сама возвращает полосам alpha 1 при смене окон. Поэтому dex-часть
// (EvoBarDimParams) подменяет WindowManagerGlobal.mParams списком, который правит
// альфу до передачи окну, а проход раз в 3 с остаётся страховкой. Прочие окна
// SystemUI выше overlay (шторка, панели, громкость) затемняет EvoBarDimTint.
//
// Второй, независимый режим - /data/local/tmp/evodeck/bar.hide ("0" | "1 <срок>"):
// те же окна получают View.GONE (нет поверхности, касаний и отступов у приложений)
// и alpha 0. <срок> - секунды CLOCK_BOOTTIME: EvoDeck его продлевает, а если
// приложение умерло, хук сам возвращает полосы. Прячем и возвращаем только то, что
// спрятали сами. Итог - /dev/evodeck/barhide.state (по нему скрипт подтверждает).
//
// Обновление окон должно идти на main thread: для этого в хук встроен
// минимальный dex-класс EvoBarDimTask (Runnable), который постится в Handler
// главного Looper. Исходник - native/bardim/EvoBarDimTask.java.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "EvoBarDimDex.h"

/** Версия хука в логе: по ней видно, что ГУ перезагружали после обновления. */
#define HOOK_VER 2

extern int pthread_create(pthread_t *thread, const void *attr, void *(*start)(void *), void *arg);
extern int pthread_detach(pthread_t thread);
struct evo_timespec { long tv_sec; long tv_nsec; };
extern int clock_gettime(int clk_id, struct evo_timespec *tp);
#define EVO_CLOCK_BOOTTIME 7
#define EVO_CLOCK_MONOTONIC 1

static int logfd = -1;
static int dimfd = -1;
static int alivefd = -1;
static volatile int running = 0;
static int hidefd = -1;
static int statefd = -1;
static volatile int g_want = -1;
static volatile int g_hide = 0;
/** Окна, которые не удалось вернуть: повторяем, пока не выйдет. */
static volatile int g_left = 0;
static volatile int g_ready = 0;

static JavaVM *g_vm = NULL;
static jobject g_handler = NULL;
static jmethodID g_post = NULL;
static jobject g_task = NULL;

static jclass g_cWMG = NULL;
static jobject g_wmg = NULL;
static jmethodID g_updateViewLayout = NULL;
static jobject g_field_mViews = NULL;
static jobject g_wmgLock = NULL;
static jmethodID g_fieldGet = NULL;
static jclass g_cList = NULL;
static jmethodID g_listSize = NULL;
static jmethodID g_listGet = NULL;
static jclass g_cView = NULL;
static jmethodID g_getLayoutParams = NULL;
static jmethodID g_setAlpha = NULL;
static jclass g_cLP = NULL;
static jmethodID g_getTitle = NULL;
static jfieldID g_fAlpha = NULL;
static jfieldID g_fType = NULL;
static jmethodID g_toString = NULL;
static jmethodID g_getVisibility = NULL;
static jmethodID g_setVisibility = NULL;

#define VIEW_GONE 8
/** Срок дальше этого - мусор или файл прошлой загрузки: полосы не прячем. */
#define HIDE_MAX_LEASE_S 600
/** Окна, которые спрятали мы, и их прежняя видимость. Только main thread. */
#define HIDDEN_MAX 8
static struct { jweak view; jint vis; } g_hidden[HIDDEN_MAX];
static char g_lastKey[128] = "";
static void *g_dexmem = NULL;

static void JNICALL evo_native_run(JNIEnv *env, jclass clazz);

static void cleanup_java(JNIEnv *env) {
    if (!env) return;
    if (g_task) { (*env)->DeleteGlobalRef(env, g_task); g_task = NULL; }
    if (g_handler) { (*env)->DeleteGlobalRef(env, g_handler); g_handler = NULL; }
    if (g_wmg) { (*env)->DeleteGlobalRef(env, g_wmg); g_wmg = NULL; }
    if (g_field_mViews) { (*env)->DeleteGlobalRef(env, g_field_mViews); g_field_mViews = NULL; }
    if (g_wmgLock) { (*env)->DeleteGlobalRef(env, g_wmgLock); g_wmgLock = NULL; }
    if (g_cWMG) { (*env)->DeleteGlobalRef(env, (jobject)g_cWMG); g_cWMG = NULL; }
    if (g_cList) { (*env)->DeleteGlobalRef(env, (jobject)g_cList); g_cList = NULL; }
    if (g_cView) { (*env)->DeleteGlobalRef(env, (jobject)g_cView); g_cView = NULL; }
    if (g_cLP) { (*env)->DeleteGlobalRef(env, (jobject)g_cLP); g_cLP = NULL; }
    g_post = NULL;
    g_updateViewLayout = NULL;
    g_fieldGet = NULL;
    g_listSize = NULL;
    g_listGet = NULL;
    g_getLayoutParams = NULL;
    g_setAlpha = NULL;
    g_getTitle = NULL;
    g_fAlpha = NULL;
    g_fType = NULL;
    g_toString = NULL;
    g_getVisibility = NULL;
    g_setVisibility = NULL;
}

static void lg(const char *fmt, ...) {
    if (logfd < 0) return;
    char b[768];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(b, sizeof(b), fmt, ap);
    va_end(ap);
    if (n > 0) {
        if (n > (int)sizeof(b) - 2) n = (int)sizeof(b) - 2;
        b[n++] = '\n';
        (void)!write(logfd, b, (size_t)n);
    }
}

static long long now_ms(void) {
    struct evo_timespec ts;
    clock_gettime(EVO_CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

/** Uptime с учётом suspend - для /proc/uptime (как cover.alive). */
static long long now_boot_sec(void) {
    struct evo_timespec ts;
    clock_gettime(EVO_CLOCK_BOOTTIME, &ts);
    return (long long)ts.tv_sec;
}

static void clear_exc(JNIEnv *env, const char *where) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        lg("exc at %s", where);
    }
}

static int jstr(JNIEnv *env, jstring s, char *out, size_t cap) {
    if (!out || cap == 0) return 0;
    out[0] = 0;
    if (!s) return 0;
    const char *p = (*env)->GetStringUTFChars(env, s, NULL);
    if (!p) { clear_exc(env, "GetStringUTFChars"); return 0; }
    snprintf(out, cap, "%s", p);
    (*env)->ReleaseStringUTFChars(env, s, p);
    return 1;
}

/** off | 1..99 -> -1 (off) | 1..99. Пустой/мусор = off. */
static int parse_dim(const char *s) {
    if (!s) return -1;
    while (*s == ' ' || *s == '\t' || *s == '\r' || *s == '\n') s++;
    if (!*s) return -1;
    if ((s[0] == 'o' || s[0] == 'O') && (s[1] == 'f' || s[1] == 'F')) return -1;
    int n = 0;
    int digits = 0;
    while (*s >= '0' && *s <= '9') {
        n = n * 10 + (*s - '0');
        digits++;
        s++;
        if (n > 100000) break;
    }
    if (!digits || n <= 0) return -1;
    if (n > 99) n = 99;
    return n;
}

/**
 * "1 <срок>" -> срок (секунды CLOCK_BOOTTIME); всё остальное -> 0 (не прятать).
 * Просроченный или слишком далёкий срок отсекает hide_active().
 */
static long long parse_hide(const char *s) {
    if (!s) return 0;
    while (*s == ' ' || *s == '\t' || *s == '\r' || *s == '\n') s++;
    if (*s != '1') return 0;
    s++;
    if (*s != ' ') return 0;
    while (*s == ' ') s++;
    long long n = 0;
    int digits = 0;
    while (*s >= '0' && *s <= '9' && digits < 12) {
        n = n * 10 + (*s - '0');
        digits++;
        s++;
    }
    return digits ? n : 0;
}

static int hide_active(long long until, long long now) {
    return until > now && until - now <= HIDE_MAX_LEASE_S;
}

/**
 * Состояние для скрипта. Строка постоянной длины и только по изменению: ftruncate не нужен, а запись
 * в уже открытый fd Enforcing не перепроверяет.
 */
static void write_state(int hide, int done, int hidden) {
    static char last[64] = "";
    if (statefd < 0) return;
    char body[64];
    snprintf(body, sizeof(body), "pid=%d hide=%d done=%d hidden=%d", (int)getpid(), hide, done, hidden);
    if (strcmp(body, last) == 0) return;
    char line[72];
    int n = snprintf(line, sizeof(line), "%-62s\n", body);
    if (n > 0 && pwrite(statefd, line, (size_t)n, 0) == (ssize_t)n) {
        snprintf(last, sizeof(last), "%s", body);
    }
}

static int get_vis(JNIEnv *env, jobject v) {
    jint vis = (*env)->CallIntMethod(env, v, g_getVisibility);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return -1; }
    return (int)vis;
}

static int set_vis(JNIEnv *env, jobject v, jint vis) {
    (*env)->CallVoidMethod(env, v, g_setVisibility, vis);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return 0; }
    return 1;
}

/** Спрятать окно, запомнив прежнюю видимость. 1 - окно не видно. *changed - меняли ли сейчас. */
static int hide_view(JNIEnv *env, jobject v, int *changed) {
    int vis = get_vis(env, v);
    if (vis == VIEW_GONE) return 1;
    if (vis < 0) return 0;
    int slot = -1;
    for (int i = 0; i < HIDDEN_MAX; i++) {
        if (g_hidden[i].view && (*env)->IsSameObject(env, g_hidden[i].view, v)) { slot = i; break; }
        // Слабая ссылка на собранный объект равна NULL - слот свободен.
        if (g_hidden[i].view && (*env)->IsSameObject(env, g_hidden[i].view, NULL)) {
            (*env)->DeleteWeakGlobalRef(env, g_hidden[i].view);
            g_hidden[i].view = NULL;
        }
        if (!g_hidden[i].view && slot < 0) slot = i;
    }
    // Некуда запомнить - не трогаем: иначе вернуть будет нечем.
    if (slot < 0) return 0;
    if (!g_hidden[slot].view) {
        g_hidden[slot].view = (*env)->NewWeakGlobalRef(env, v);
        if (!g_hidden[slot].view) { clear_exc(env, "NewWeakGlobalRef"); return 0; }
    }
    g_hidden[slot].vis = vis;
    if (!set_vis(env, v, VIEW_GONE)) return 0;
    *changed += 1;
    return 1;
}

/** Вернуть всё, что спрятали мы. Возвращает, сколько окон вернуть не удалось. */
static int restore_views(JNIEnv *env, int *changed) {
    int left = 0;
    for (int i = 0; i < HIDDEN_MAX; i++) {
        if (!g_hidden[i].view) continue;
        jobject v = (*env)->NewLocalRef(env, g_hidden[i].view);
        if (v) {
            int ok = 1;
            // Не GONE - окно уже показала сама SystemUI.
            if (get_vis(env, v) == VIEW_GONE) {
                ok = set_vis(env, v, g_hidden[i].vis);
                if (ok) *changed += 1;
            }
            (*env)->DeleteLocalRef(env, v);
            if (!ok) { left++; continue; }
        }
        (*env)->DeleteWeakGlobalRef(env, g_hidden[i].view);
        g_hidden[i].view = NULL;
    }
    return left;
}

/** Альфа полос для текущих значений: затемнение до нуля не доходит, ноль - только «скрыть». */
static float want_alpha(int val, int hide) {
    if (hide) return 0.0f;
    float a = (val < 0) ? 1.0f : (float)(1.0 - (double)val / 100.0);
    return a < 0.01f ? 0.01f : a;
}

static jfloat JNICALL evo_native_alpha(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    int val = g_want, hide = g_hide;
    return (val < 0 && !hide) ? -1.0f : want_alpha(val, hide);
}

static jint JNICALL evo_native_tint(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    int val = g_want;
    return val > 0 ? val : 0;
}

static void JNICALL evo_native_log(JNIEnv *env, jclass clazz, jstring s) {
    (void)clazz;
    char b[512];
    if (jstr(env, s, b, sizeof(b))) lg("%s", b);
}

/** Загрузить класс через system class loader (надёжно для boot-классов). */
static jclass load_class(JNIEnv *env, jobject cl, jmethodID loadClass, const char *name) {
    if (!cl || !loadClass) return NULL;
    // ClassLoader.loadClass принимает бинарное имя через точки (не слэши JNI).
    char dotted[256];
    size_t i = 0;
    for (; name && name[i] && i + 1 < sizeof(dotted); i++) {
        dotted[i] = (name[i] == '/') ? '.' : name[i];
    }
    dotted[i] = 0;
    jstring nm = (*env)->NewStringUTF(env, dotted);
    if (!nm) return NULL;
    jclass res = (jclass)(*env)->CallObjectMethod(env, cl, loadClass, nm);
    (*env)->DeleteLocalRef(env, nm);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        lg("loadClass %s failed", dotted);
        return NULL;
    }
    return res;
}

static int init_java(JNIEnv *env) {
    if (g_ready) return 1;
    cleanup_java(env);

    jclass c_CL = (*env)->FindClass(env, "java/lang/ClassLoader");
    if (!c_CL) { clear_exc(env, "FindClass ClassLoader"); return 0; }
    jmethodID m_getSysCL = (*env)->GetStaticMethodID(env, c_CL, "getSystemClassLoader",
                                                     "()Ljava/lang/ClassLoader;");
    jmethodID m_loadClass = (*env)->GetMethodID(env, c_CL, "loadClass",
                                                "(Ljava/lang/String;)Ljava/lang/Class;");
    jobject syscl = m_getSysCL ? (*env)->CallStaticObjectMethod(env, c_CL, m_getSysCL) : NULL;
    clear_exc(env, "getSystemClassLoader");
    if (!syscl || !m_loadClass) { lg("init: no system classloader"); return 0; }

    // 1) Загружаем встроенный dex с EvoBarDimTask через InMemoryDexClassLoader.
    jclass c_IDCL = load_class(env, syscl, m_loadClass, "dalvik/system/InMemoryDexClassLoader");
    if (!c_IDCL) { (*env)->DeleteLocalRef(env, syscl); return 0; }
    jmethodID m_idclInit = (*env)->GetMethodID(env, c_IDCL, "<init>",
                                               "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    clear_exc(env, "IDCL <init>");
    if (!m_idclInit) {
        (*env)->DeleteLocalRef(env, c_IDCL);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    if (!g_dexmem) {
        g_dexmem = malloc(g_dex_len);
        if (!g_dexmem) {
            (*env)->DeleteLocalRef(env, c_IDCL);
            (*env)->DeleteLocalRef(env, syscl);
            return 0;
        }
        memcpy(g_dexmem, g_dex, g_dex_len);
    }
    jobject dexbuf = (*env)->NewDirectByteBuffer(env, g_dexmem, (jlong)g_dex_len);
    clear_exc(env, "NewDirectByteBuffer");
    jobject loader = dexbuf ? (*env)->NewObject(env, c_IDCL, m_idclInit, dexbuf, syscl) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lg("init: IDCL create failed"); loader = NULL; }
    if (!loader) {
        (*env)->DeleteLocalRef(env, c_IDCL);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    jclass c_task = load_class(env, loader, m_loadClass, "EvoBarDimTask");
    if (!c_task) {
        (*env)->DeleteLocalRef(env, loader);
        (*env)->DeleteLocalRef(env, c_IDCL);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    JNINativeMethod native_methods[] = {
        { "nativeRun", "()V", (void *)evo_native_run },
        { "nativeAlpha", "()F", (void *)evo_native_alpha },
        { "nativeTint", "()I", (void *)evo_native_tint },
        { "nativeLog", "(Ljava/lang/String;)V", (void *)evo_native_log }
    };
    if ((*env)->RegisterNatives(env, c_task, native_methods, 4) != 0) {
        clear_exc(env, "RegisterNatives");
        lg("init: RegisterNatives failed");
        (*env)->DeleteLocalRef(env, c_task);
        (*env)->DeleteLocalRef(env, loader);
        (*env)->DeleteLocalRef(env, c_IDCL);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    jmethodID m_taskInit = (*env)->GetMethodID(env, c_task, "<init>", "()V");
    jobject task = m_taskInit ? (*env)->NewObject(env, c_task, m_taskInit) : NULL;
    clear_exc(env, "EvoBarDimTask <init>");
    if (!task) {
        (*env)->DeleteLocalRef(env, c_task);
        (*env)->DeleteLocalRef(env, loader);
        (*env)->DeleteLocalRef(env, c_IDCL);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    g_task = (*env)->NewGlobalRef(env, task);
    (*env)->DeleteLocalRef(env, task);
    (*env)->DeleteLocalRef(env, c_task);
    (*env)->DeleteLocalRef(env, loader);
    (*env)->DeleteLocalRef(env, c_IDCL);
    (*env)->DeleteLocalRef(env, dexbuf);

    // 2) Handler главного Looper.
    jclass c_Looper = load_class(env, syscl, m_loadClass, "android/os/Looper");
    jmethodID m_getMain = c_Looper ? (*env)->GetStaticMethodID(env, c_Looper, "getMainLooper",
                                                               "()Landroid/os/Looper;") : NULL;
    jobject looper = m_getMain ? (*env)->CallStaticObjectMethod(env, c_Looper, m_getMain) : NULL;
    clear_exc(env, "getMainLooper");
    jclass c_Handler = load_class(env, syscl, m_loadClass, "android/os/Handler");
    jmethodID m_hInit = c_Handler ? (*env)->GetMethodID(env, c_Handler, "<init>",
                                                        "(Landroid/os/Looper;)V") : NULL;
    jobject handler = (m_hInit && looper) ? (*env)->NewObject(env, c_Handler, m_hInit, looper) : NULL;
    clear_exc(env, "Handler <init>");
    g_post = c_Handler ? (*env)->GetMethodID(env, c_Handler, "post", "(Ljava/lang/Runnable;)Z") : NULL;
    if (!handler || !g_post) {
        lg("init: Handler failed handler=%p post=%p", handler, g_post);
        if (c_Handler) (*env)->DeleteLocalRef(env, c_Handler);
        if (c_Looper) (*env)->DeleteLocalRef(env, c_Looper);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    g_handler = (*env)->NewGlobalRef(env, handler);
    (*env)->DeleteLocalRef(env, handler);
    (*env)->DeleteLocalRef(env, c_Handler);
    (*env)->DeleteLocalRef(env, c_Looper);

    // 3) WindowManagerGlobal + reflection mViews.
    jclass cWMG = load_class(env, syscl, m_loadClass, "android/view/WindowManagerGlobal");
    jmethodID m_getInstance = cWMG ? (*env)->GetStaticMethodID(env, cWMG, "getInstance",
                                                               "()Landroid/view/WindowManagerGlobal;") : NULL;
    jobject wmg = m_getInstance ? (*env)->CallStaticObjectMethod(env, cWMG, m_getInstance) : NULL;
    clear_exc(env, "WindowManagerGlobal.getInstance");
    g_updateViewLayout = cWMG ? (*env)->GetMethodID(env, cWMG, "updateViewLayout",
        "(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V") : NULL;
    clear_exc(env, "updateViewLayout");
    if (!cWMG || !wmg || !g_updateViewLayout) {
        lg("init: WMG failed cls=%p wmg=%p upd=%p", cWMG, wmg, g_updateViewLayout);
        if (cWMG) (*env)->DeleteLocalRef(env, cWMG);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    g_cWMG = (jclass)(*env)->NewGlobalRef(env, cWMG);
    g_wmg = (*env)->NewGlobalRef(env, wmg);
    (*env)->DeleteLocalRef(env, wmg);

    jclass c_Class = load_class(env, syscl, m_loadClass, "java/lang/Class");
    jmethodID m_getDeclaredField = c_Class ? (*env)->GetMethodID(env, c_Class, "getDeclaredField",
                                                                 "(Ljava/lang/String;)Ljava/lang/reflect/Field;") : NULL;
    jclass c_Field = load_class(env, syscl, m_loadClass, "java/lang/reflect/Field");
    jmethodID m_setAccessible = c_Field ? (*env)->GetMethodID(env, c_Field, "setAccessible", "(Z)V") : NULL;
    g_fieldGet = c_Field ? (*env)->GetMethodID(env, c_Field, "get", "(Ljava/lang/Object;)Ljava/lang/Object;") : NULL;
    jstring fname = (*env)->NewStringUTF(env, "mViews");
    jobject fld = (m_getDeclaredField && fname)
        ? (*env)->CallObjectMethod(env, g_cWMG, m_getDeclaredField, fname) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lg("init: getDeclaredField(mViews) failed"); fld = NULL; }
    if (fname) (*env)->DeleteLocalRef(env, fname);
    if (fld && m_setAccessible) {
        (*env)->CallVoidMethod(env, fld, m_setAccessible, JNI_TRUE);
        clear_exc(env, "setAccessible");
        g_field_mViews = (*env)->NewGlobalRef(env, fld);
    }
    if (fld) (*env)->DeleteLocalRef(env, fld);
    if (c_Class) (*env)->DeleteLocalRef(env, c_Class);
    if (c_Field) (*env)->DeleteLocalRef(env, c_Field);
    if (!g_field_mViews || !g_fieldGet) {
        lg("init: mViews field unavailable");
        (*env)->DeleteLocalRef(env, cWMG);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    // mLock: снимок mViews и обход окон делаем под тем же монитором, что и WindowManagerGlobal.
    {
        jstring lname = (*env)->NewStringUTF(env, "mLock");
        jobject lfld = (m_getDeclaredField && lname)
            ? (*env)->CallObjectMethod(env, g_cWMG, m_getDeclaredField, lname) : NULL;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lfld = NULL; }
        if (lname) (*env)->DeleteLocalRef(env, lname);
        if (lfld && m_setAccessible) {
            (*env)->CallVoidMethod(env, lfld, m_setAccessible, JNI_TRUE);
            clear_exc(env, "mLock setAccessible");
            jobject lobj = (*env)->CallObjectMethod(env, lfld, g_fieldGet, g_wmg);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lobj = NULL; }
            if (lobj) {
                g_wmgLock = (*env)->NewGlobalRef(env, lobj);
                (*env)->DeleteLocalRef(env, lobj);
            }
        }
        if (lfld) (*env)->DeleteLocalRef(env, lfld);
        if (!g_wmgLock) lg("init: mLock unavailable");
    }

    jclass cList = load_class(env, syscl, m_loadClass, "java/util/ArrayList");
    jclass cView = load_class(env, syscl, m_loadClass, "android/view/View");
    jclass cLP = load_class(env, syscl, m_loadClass, "android/view/WindowManager$LayoutParams");
    jclass cObj = load_class(env, syscl, m_loadClass, "java/lang/Object");
    g_listSize = cList ? (*env)->GetMethodID(env, cList, "size", "()I") : NULL;
    g_listGet = cList ? (*env)->GetMethodID(env, cList, "get", "(I)Ljava/lang/Object;") : NULL;
    g_getLayoutParams = cView ? (*env)->GetMethodID(env, cView, "getLayoutParams",
                                                    "()Landroid/view/ViewGroup$LayoutParams;") : NULL;
    g_setAlpha = cView ? (*env)->GetMethodID(env, cView, "setAlpha", "(F)V") : NULL;
    g_getVisibility = cView ? (*env)->GetMethodID(env, cView, "getVisibility", "()I") : NULL;
    g_setVisibility = cView ? (*env)->GetMethodID(env, cView, "setVisibility", "(I)V") : NULL;
    g_getTitle = cLP ? (*env)->GetMethodID(env, cLP, "getTitle", "()Ljava/lang/CharSequence;") : NULL;
    g_fAlpha = cLP ? (*env)->GetFieldID(env, cLP, "alpha", "F") : NULL;
    g_fType = cLP ? (*env)->GetFieldID(env, cLP, "type", "I") : NULL;
    g_toString = cObj ? (*env)->GetMethodID(env, cObj, "toString", "()Ljava/lang/String;") : NULL;
    clear_exc(env, "cache ids");
    if (!cList || !cView || !cLP || !cObj || !g_listSize || !g_listGet ||
        !g_getLayoutParams || !g_getTitle || !g_fAlpha || !g_fType || !g_toString ||
        !g_getVisibility || !g_setVisibility) {
        lg("init: classes/ids failed list=%p view=%p lp=%p title=%p alpha=%p toStr=%p",
           cList, cView, cLP, g_getTitle, g_fAlpha, g_toString);
        (*env)->DeleteLocalRef(env, syscl);
        return 0;
    }
    g_cList = (jclass)(*env)->NewGlobalRef(env, cList);
    g_cView = (jclass)(*env)->NewGlobalRef(env, cView);
    g_cLP = (jclass)(*env)->NewGlobalRef(env, cLP);
    (*env)->DeleteLocalRef(env, cList);
    (*env)->DeleteLocalRef(env, cView);
    (*env)->DeleteLocalRef(env, cLP);
    (*env)->DeleteLocalRef(env, cObj);
    (*env)->DeleteLocalRef(env, cWMG);
    (*env)->DeleteLocalRef(env, syscl);

    g_ready = 1;
    lg("init_java ready task=%p handler=%p wmg=%p", g_task, g_handler, g_wmg);
    return 1;
}

/** Выполняется на main thread SystemUI (Handler.post). */
static void JNICALL evo_native_run(JNIEnv *env, jclass clazz) {
    (void)clazz;
    if (!g_ready || !env) return;
    int val = g_want;
    int hide = g_hide;
    float alpha = want_alpha(val, hide);
    // Все окна SystemUI для лога: заголовок:тип:альфа:видимость.
    char wins[512] = "";
    size_t winLen = 0;

    if ((*env)->PushLocalFrame(env, 64) != 0) return;
    int done = 0, changed = 0, total = -1, hidden = 0;
    char err[64] = "";
    int locked = 0;
    if (g_wmgLock && (*env)->MonitorEnter(env, g_wmgLock) == JNI_OK) locked = 1;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    jobject views = (*env)->CallObjectMethod(env, g_field_mViews, g_fieldGet, g_wmg);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        snprintf(err, sizeof(err), "fieldget");
        views = NULL;
    }
    if (views) {
        jint n = (*env)->CallIntMethod(env, views, g_listSize);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); n = 0; }
        total = (int)n;
        for (int i = 0; i < n && i < 128; i++) {
            jobject v = (*env)->CallObjectMethod(env, views, g_listGet, i);
            if ((*env)->ExceptionCheck(env) || !v) {
                if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                if (v) (*env)->DeleteLocalRef(env, v);
                continue;
            }
            jobject lp = (*env)->CallObjectMethod(env, v, g_getLayoutParams);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lp = NULL; }
            if (lp && (*env)->IsInstanceOf(env, lp, g_cLP)) {
                jobject titleObj = (*env)->CallObjectMethod(env, lp, g_getTitle);
                if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); titleObj = NULL; }
                char title[160];
                title[0] = 0;
                if (titleObj) {
                    jstring ts = (jstring)(*env)->CallObjectMethod(env, titleObj, g_toString);
                    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); ts = NULL; }
                    if (ts) {
                        jstr(env, ts, title, sizeof(title));
                        (*env)->DeleteLocalRef(env, ts);
                    }
                    (*env)->DeleteLocalRef(env, titleObj);
                }
                if (strstr(title, "BottomCarSystemBar") || strstr(title, "TopCarSystemBar")) {
                    jfloat cur = (*env)->GetFloatField(env, lp, g_fAlpha);
                    float diff = cur - alpha;
                    if (diff < 0) diff = -diff;
                    if (!(diff <= 0.001f)) {
                        (*env)->SetFloatField(env, lp, g_fAlpha, alpha);
                        (*env)->CallVoidMethod(env, g_wmg, g_updateViewLayout, v, lp);
                        if ((*env)->ExceptionCheck(env)) {
                            (*env)->ExceptionClear(env);
                            (*env)->SetFloatField(env, lp, g_fAlpha, cur);
                            if (!err[0]) snprintf(err, sizeof(err), "update");
                        } else {
                            changed++;
                        }
                    }
                    if (hide && hide_view(env, v, &changed)) hidden++;
                    done++;
                }
                if (winLen < sizeof(wins) - 1) {
                    int w = snprintf(wins + winLen, sizeof(wins) - winLen, " %.40s:%d:%.2f:%d", title,
                                     (int)(*env)->GetIntField(env, lp, g_fType),
                                     (double)(*env)->GetFloatField(env, lp, g_fAlpha), get_vis(env, v));
                    if (w > 0) winLen += (size_t)w;
                }
            }
            if (lp) (*env)->DeleteLocalRef(env, lp);
            (*env)->DeleteLocalRef(env, v);
        }
        (*env)->DeleteLocalRef(env, views);
    }
    if (locked) {
        (*env)->MonitorExit(env, g_wmgLock);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    // Альфа к этому моменту уже обычная или затемнённая: полосы возвращаются без вспышки.
    if (!hide) hidden = restore_views(env, &changed);
    g_left = hide ? 0 : hidden;
    (*env)->PopLocalFrame(env, NULL);
    write_state(hide, done, hidden);

    static char lastWins[512] = "";
    if (strcmp(wins, lastWins) != 0) {
        snprintf(lastWins, sizeof(lastWins), "%s", wins);
        lg("windows%s", wins);
    }

    char key[128];
    snprintf(key, sizeof(key), "%d/%d/%d/%d/%d/%d/%s", val, hide, done, hidden, changed, total, err);
    if (changed > 0 || strcmp(key, g_lastKey) != 0) {
        snprintf(g_lastKey, sizeof(g_lastKey), "%s", key);
        lg("apply val=%d hide=%d done=%d hidden=%d changed=%d total=%d alpha=%.2f%s%s",
           val, hide, done, hidden, changed, total, alpha, err[0] ? " err=" : "", err);
    }
}

static void write_alive(void) {
    static int last_len = 0;
    if (alivefd < 0) {
        alivefd = open("/dev/evodeck/bardim.alive", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    }
    if (alivefd >= 0) {
        char ab[32];
        int an = snprintf(ab, sizeof(ab), "%lld\n", now_boot_sec());
        lseek(alivefd, 0, SEEK_SET);
        (void)!write(alivefd, ab, (size_t)an);
        // Обрезать нужно, только если строка стала короче: каждый ftruncate в /dev - отказ в журнале ядра.
        if (an < last_len) (void)ftruncate(alivefd, an);
        last_len = an;
    }
}

static void *loop_thread(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    JavaVM *vm = NULL;
    void *nh = dlopen("/apex/com.android.art/lib64/libnativehelper.so", RTLD_NOW);
    if (!nh) nh = dlopen("/apex/com.android.art/lib/libnativehelper.so", RTLD_NOW);
    if (!nh) { lg("thread dlopen nativehelper failed"); return NULL; }
    jint (*get_vms)(JavaVM **, jsize, jsize *) =
        (jint (*)(JavaVM **, jsize, jsize *))dlsym(nh, "JNI_GetCreatedJavaVMs");
    if (!get_vms) { lg("thread no get_vms"); return NULL; }
    jsize n = 0;
    if (get_vms(&vm, 1, &n) != JNI_OK || !vm) { lg("thread no vm"); return NULL; }
    g_vm = vm;
    int attached = 0;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK || !env) {
            lg("thread attach failed");
            return NULL;
        }
        attached = 1;
    }

    int ready = 0;
    while (running && !ready) {
        // Heartbeat пишем и во время ретраев init_java: иначе скрипт считает хук
        // зависшим и перезапускает SystemUI по кругу.
        write_alive();
        if ((*env)->PushLocalFrame(env, 64) == 0) {
            ready = init_java(env);
            (*env)->PopLocalFrame(env, NULL);
        }
        if (!ready) {
            cleanup_java(env);
            lg("init_java failed, retry in 3s");
            for (int i = 0; i < 3 && running; i++) {
                sleep(1);
                write_alive();
            }
        }
    }
    if (!ready) {
        if (attached) (*vm)->DetachCurrentThread(vm);
        return NULL;
    }

    int lastVal = -2;
    int lastHide = 0;
    long long hideUntil = 0;
    long long lastScanAt = 0;
    long long lastModemTick = 0;
    // bar.dim читаем чаще heartbeat: полосы идут за overlay без заметного отставания.
    for (unsigned beat = 0; running; beat++) {
        if (beat % 4 == 0) write_alive();
        int val = -1;
        if (dimfd >= 0) {
            char b[32];
            memset(b, 0, sizeof(b));
            ssize_t rn = pread(dimfd, b, sizeof(b) - 1, 0);
            if (rn > 0) {
                b[rn] = 0;
                val = parse_dim(b);
            }
        }
        if (hidefd >= 0) {
            char hb[32];
            memset(hb, 0, sizeof(hb));
            ssize_t hn = pread(hidefd, hb, sizeof(hb) - 1, 0);
            // Пусто - скрипт как раз переписывает файл: оставляем прежний срок.
            if (hn > 0) hideUntil = parse_hide(hb);
        }
        int hide = hide_active(hideUntil, now_boot_sec());
        long long now = now_ms();
        int post = 0;
        if (val != lastVal || hide != lastHide) {
            if (hide != lastHide) lg("hide %d -> %d until=%lld", lastHide, hide, hideUntil);
            lastVal = val;
            lastHide = hide;
            lastScanAt = now;
            g_want = val;
            g_hide = hide;
            post = 1;
        } else if ((val >= 0 || hide || g_left > 0) && now - lastScanAt >= (hide ? 1000 : 3000)) {
            // SystemUI/конфиг мог пересоздать или показать окна - периодически применяем снова.
            lastScanAt = now;
            g_want = val;
            g_hide = hide;
            post = 1;
        }
        // Индикатор модема читает tmpfs-состояние в Java-задаче; обновляем раз в секунду,
        // даже если затемнение/скрытие полос не менялись.
        if (!post && now - lastModemTick >= 1000) {
            lastModemTick = now;
            post = 1;
        }
        if (post && g_ready && g_handler && g_task && g_post) {
            (*env)->CallBooleanMethod(env, g_handler, g_post, g_task);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
        }
        usleep(100000);
    }
    lg("thread exit");
    if (attached) (*vm)->DetachCurrentThread(vm);
    return NULL;
}

__attribute__((constructor)) static void evo_init(void) {
    logfd = open("/data/local/tmp/evodeck/logs/bardim-hook.log",
                 O_WRONLY | O_CREAT | O_APPEND, 0666);
    dimfd = open("/data/local/tmp/evodeck/bar.dim", O_RDONLY);
    if (dimfd < 0) {
        dimfd = open("/data/local/tmp/evodeck/bar.dim", O_RDWR | O_CREAT, 0666);
    }
    alivefd = open("/dev/evodeck/bardim.alive", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    hidefd = open("/data/local/tmp/evodeck/bar.hide", O_RDONLY);
    if (hidefd < 0) {
        hidefd = open("/data/local/tmp/evodeck/bar.hide", O_RDWR | O_CREAT, 0666);
    }
    statefd = open("/dev/evodeck/barhide.state", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    write_state(0, 0, 0);
    lg("init ver=%d pid=%d uid=%d dimfd=%d alivefd=%d hidefd=%d statefd=%d",
       HOOK_VER, (int)getpid(), (int)getuid(), dimfd, alivefd, hidefd, statefd);
    running = 1;
    pthread_t th;
    if (pthread_create(&th, NULL, loop_thread, NULL) == 0) {
        pthread_detach(th);
    } else {
        lg("pthread_create failed");
    }
}
