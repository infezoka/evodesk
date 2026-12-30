// EvoCarVoiceHook - com.seres.settings (arm64): убирает выбранные голосовые фразы Настроек. Набор - строка в
// run/car-voice.on: «0» - звучит всё; «1 4110 4111 light phone other» - молчат перечисленные. Файл читается раз в
// секунду, применяется после двух одинаковых чтений подряд (запись на миг обнуляет файл). Разбор прошивки, риски и
// проверка - docs/MUTE-VOICE.md.
//
// Методы не перехватываются, код Настроек не меняется, в CAN и CarProperty ничего не пишется. Меняются значения в уже
// созданных объектах, и все возвращаются, когда пункт снят:
//   <номер> - GlobalAdasTts.voices: поле SpeakBeam.support = false. needSpeak() сам пропускает такие записи, поэтому
//             не запрашивается аудиофокус. Нужны совпадения и номера, и имени (KNOWN);
//   other   - записи того же списка, которых в KNOWN нет (другая прошивка);
//   light   - EnergyGlobalUi.playAudioCallback: вместо Runnable с open_light_* - незапущенный Thread, его run() пуст;
//   phone   - WirelessChargeSignal.phoneForget («телефон ещё заряжается»): новый CarDataInt без слушателей.
// Звуки без речи (режимы езды, сигнал о мощности) идут другими путями и не трогаются.
// Имена в этой сборке Настроек другие - пункт не меняется и попадает в miss=.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

// NDK sysroot в этом окружении без pthread.h/time.h - минимальные объявления (как в EvoCoverHook.c).
extern int pthread_create(pthread_t *thread, const void *attr, void *(*start)(void *), void *arg);
extern int pthread_detach(pthread_t thread);
struct evo_timespec { long tv_sec; long tv_nsec; };
extern int clock_gettime(int clk_id, struct evo_timespec *tp);
#define EVO_CLOCK_BOOTTIME 7

#define HOOK_VER 3
#ifndef EVO_BASE
#define EVO_BASE "/data/local/tmp/evodeck"
#define EVO_ALIVE "/dev/evodeck/carvoice.alive"
#define EVO_JNI_LIB "/apex/com.android.art/lib64/libnativehelper.so"
/** Процесс моложе - App.onCreate мог не закончиться: раньше времени создали бы чужие объекты. */
#define MIN_AGE_S 30
#define VERIFY_EVERY 10
#endif

#define N_KNOWN 17
static const struct { const char *id; const char *action; } KNOWN[N_KNOWN] = {
    { "4100", "ADS_SPEAK_TAKE_OVER_LEVEL_1" },
    { "4101", "ADS_SPEAK_LANE_ASSIST_IS_NOT_AVAILABLE" },
    { "4102", "ADS_SPEAK_TAKE_OVER_LEVEL_2" },
    { "4103", "ADS_SPEAK_TAKE_OVER_LEVEL_3" },
    { "4104", "ADS_SPEAK_LANE_CRUISE_IS_OFFLINE" },
    { "4105", "ADS_SPEAK_ADAPTIVE_CRUISE_IS_OFFLINE" },
    { "4106", "ADS_SPEAK_LANE_CRUISE_IS_ACTIVE" },
    { "4107", "ADS_SPEAK_ADAPTIVE_CRUISE_IS_ACTIVE_IN_PROGRESS" },
    { "4108", "ADS_SPEAK_ADAPTIVE_CRUISE_IS_ACTIVE" },
    { "4109", "ADS_SPEAK_BEWARE_BEHIND" },
    { "4110", "ADS_SPEAK_BEWARE_DOOR_LEFT" },
    { "4111", "ADS_SPEAK_BEWARE_DOOR_RIGHT" },
    { "4112", "ADS_SPEAK_LANE_CRUISE_IS_PAUSED" },
    { "4113", "ADS_SPEAK_LANE_CHANGE_LEFT" },
    { "4114", "ADS_SPEAK_LANE_CHANGE_RIGHT" },
    { "4115", "ADS_SPEAK_RCTA_LEFT" },
    { "4116", "ADS_SPEAK_RCTA_RIGHT" },
};
#define MAX_VOICES 64
#define PHONE_KEY "ID_VCH_WIRELESS_CHG_FORGET"

static int logfd = -1, flagfd = -1, alivefd = -1;
/** Все фразы GlobalAdasTts.voices; known - место в KNOWN, -1 - незнакомая. */
static struct { jobject bean; jboolean orig; int known; char id[16]; char action[80]; } voice[MAX_VOICES];
static int n_voices = 0;
static jfieldID f_support;
static jobject light_lazy, light_orig, light_noop;
static jfieldID light_value;
static jobject phone_signal, phone_orig, phone_mute;
static jfieldID phone_field, phone_last;
static jmethodID phone_change;
static int phone_seen = 0;

#define SET_MAX 200
/** Итог: сколько значений сменить не удалось и чего из выбранного нет в этой сборке. */
struct state { int bad; char miss[160]; };

static void lg(const char *fmt, ...) {
    if (logfd < 0) return;
    char b[512];
    struct evo_timespec ts = { 0, 0 };
    clock_gettime(EVO_CLOCK_BOOTTIME, &ts);
    int k = snprintf(b, sizeof(b), "up=%ld ", ts.tv_sec);
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(b + k, sizeof(b) - (size_t)k - 1, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    n += k;
    if (n > (int)sizeof(b) - 2) n = (int)sizeof(b) - 2;
    b[n++] = '\n';
    (void)!write(logfd, b, (size_t)n);
}

static long uptime_s(void) {
    struct evo_timespec ts = { 0, 0 };
    clock_gettime(EVO_CLOCK_BOOTTIME, &ts);
    return ts.tv_sec;
}

/** Возраст процесса, с; -1 - не прочитан. Поле 22 /proc/self/stat, тики по 1/100 с. */
static long age_s(void) {
    char b[1024];
    int fd = open("/proc/self/stat", O_RDONLY);
    if (fd < 0) return -1;
    ssize_t n = read(fd, b, sizeof(b) - 1);
    close(fd);
    if (n <= 0) return -1;
    b[n] = 0;
    char *p = strrchr(b, ')');
    if (!p) return -1;
    p++; // пробел перед полем 3; до поля 22 - ещё 19
    for (int i = 0; i < 19 && p; i++) p = strchr(p + 1, ' ');
    if (!p) return -1;
    long t = 0;
    for (p++; *p >= '0' && *p <= '9'; p++) t = t * 10 + (*p - '0');
    return uptime_s() - t / 100;
}

/** Набор из файла без перевода строки; 0 - файла нет или строка дописана не до конца. */
static int read_set(char *out) {
    ssize_t n = flagfd < 0 ? -1 : pread(flagfd, out, SET_MAX - 1, 0);
    if (n < 2) return 0;
    out[n] = 0;
    char *e = strchr(out, '\n');
    if (!e) return 0;
    *e = 0;
    return 1;
}

/** Включено и пункт [tok] выбран. */
static int has(const char *set, const char *tok) {
    if (set[0] != '1') return 0;
    size_t n = strlen(tok);
    for (const char *p = set; (p = strstr(p, tok)); p += n)
        if (p > set && p[-1] == ' ' && (p[n] == ' ' || !p[n])) return 1;
    return 0;
}

static void miss(struct state *s, const char *tok) {
    size_t n = strlen(s->miss);
    snprintf(s->miss + n, sizeof(s->miss) - n, "%s%s", n ? "," : "", tok);
}

/** Строка постоянной длины: ftruncate под Enforcing запрещён (docs/EXTRA-DIM.md), а так он не нужен. */
static void beat(const char *set, const struct state *s) {
    if (alivefd < 0) return;
    char b[480], l[460];
    snprintf(l, sizeof(l), "%ld ver=%d voices=%d bad=%d miss=%s set=%s", uptime_s(), HOOK_VER, n_voices, s->bad,
             s->miss[0] ? s->miss : "-", set);
    snprintf(b, sizeof(b), "%-458s\n", l);
    (void)!pwrite(alivefd, b, 459, 0);
}

/** Есть исключение - снять и вернуть 1. */
static int exc(JNIEnv *env, const char *where) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env);
    if (where) lg("exception at %s", where);
    return 1;
}

static jmethodID method(JNIEnv *env, jclass c, const char *name, const char *sig) {
    jmethodID m = c ? (*env)->GetMethodID(env, c, name, sig) : NULL;
    return exc(env, name) ? NULL : m;
}

static jfieldID field(JNIEnv *env, jclass c, const char *name, const char *sig) {
    jfieldID f = c ? (*env)->GetFieldID(env, c, name, sig) : NULL;
    return exc(env, name) ? NULL : f;
}

/** obj.name() без аргументов, результат - объект; NULL при любой неудаче. */
static jobject call(JNIEnv *env, jobject obj, const char *name, const char *sig) {
    if (!obj) return NULL;
    jmethodID m = method(env, (*env)->GetObjectClass(env, obj), name, sig);
    jobject r = m ? (*env)->CallObjectMethod(env, obj, m) : NULL;
    return exc(env, name) ? NULL : r;
}

static jobject get(JNIEnv *env, jobject obj, const char *name, const char *sig) {
    if (!obj) return NULL;
    jfieldID f = field(env, (*env)->GetObjectClass(env, obj), name, sig);
    return f ? (*env)->GetObjectField(env, obj, f) : NULL;
}

static void str(JNIEnv *env, jobject s, char *out, size_t cap) {
    out[0] = 0;
    if (!s) return;
    const char *p = (*env)->GetStringUTFChars(env, (jstring)s, NULL);
    if (!p) { exc(env, "string"); return; }
    snprintf(out, cap, "%s", p);
    (*env)->ReleaseStringUTFChars(env, (jstring)s, p);
}

/** Класс приложения; loadClass класс не инициализирует. */
static jclass load(JNIEnv *env, jobject cl, const char *name) {
    jmethodID m = method(env, (*env)->GetObjectClass(env, cl), "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring s = m ? (*env)->NewStringUTF(env, name) : NULL;
    jobject c = s ? (*env)->CallObjectMethod(env, cl, m, s) : NULL;
    if (exc(env, NULL) || !c) { lg("no class %s", name); return NULL; }
    return (jclass)c;
}

/** Слушатель функции [getter] нужного класса из CallbackFunction.specialReceiverMap; новых объектов не создаёт. */
static jobject receiver(JNIEnv *env, jobject pools, const char *getter, const char *sig, jclass want) {
    jobject fn = call(env, pools, getter, sig);
    jobject map = get(env, fn, "specialReceiverMap", "Ljava/util/concurrent/ConcurrentHashMap;");
    jobject set = call(env, map, "entrySet", "()Ljava/util/Set;");
    jobjectArray a = (jobjectArray)call(env, set, "toArray", "()[Ljava/lang/Object;");
    if (!a || !want) return NULL;
    jsize n = (*env)->GetArrayLength(env, a);
    for (jsize i = 0; i < n && i < 64; i++) {
        jobject key = call(env, (*env)->GetObjectArrayElement(env, a, i), "getKey", "()Ljava/lang/Object;");
        if (key && (*env)->IsInstanceOf(env, key, want)) return key;
    }
    return NULL;
}

static void find_voices(JNIEnv *env, jobject cl, jobject pools) {
    jclass c = load(env, cl, "com.seres.settings.page.common.global.GlobalAdasTts$1");
    jobject l = receiver(env, pools, "getAdasTts", "()Lcom/seres/baselib/car/function/adastts/AdasTtsFunction;", c);
    jobject tts = get(env, l, "this$0", "Lcom/seres/settings/page/common/global/GlobalAdasTts;");
    jobject list = call(env, tts, "getVoices", "()Ljava/util/List;");
    jobjectArray a = (jobjectArray)call(env, list, "toArray", "()[Ljava/lang/Object;");
    jclass beam = load(env, cl, "com.seres.baselib.car.function.adastts.SpeakBeam");
    if (!a || !beam) { lg("voices not found (listener=%d)", l != NULL); return; }
    jfieldID f = field(env, beam, "support", "Z");
    if (!f) return;
    jsize n = (*env)->GetArrayLength(env, a);
    if (n < 1 || n > MAX_VOICES) { lg("voices: unexpected size %d", (int)n); return; }
    int k = 0;
    for (jsize i = 0; i < n; i++) {
        jobject b = (*env)->GetObjectArrayElement(env, a, i);
        if (!b || !(*env)->IsInstanceOf(env, b, beam)) continue;
        str(env, call(env, b, "getId", "()Ljava/lang/String;"), voice[k].id, sizeof(voice[k].id));
        str(env, call(env, b, "getAction", "()Ljava/lang/String;"), voice[k].action, sizeof(voice[k].action));
        voice[k].known = -1;
        for (int d = 0; d < N_KNOWN; d++)
            if (!strcmp(voice[k].id, KNOWN[d].id) && !strcmp(voice[k].action, KNOWN[d].action)) voice[k].known = d;
        voice[k].orig = (*env)->GetBooleanField(env, b, f);
        voice[k].bean = (*env)->NewGlobalRef(env, b);
        lg("voice %s %s support=%d%s", voice[k].id, voice[k].action, (int)voice[k].orig, voice[k].known < 0 ? " (other)" : "");
        if (voice[k].bean) k++;
    }
    f_support = f;
    n_voices = k;
}

static void find_light(JNIEnv *env, jobject cl, jobject pools) {
    jclass c = load(env, cl, "com.seres.settings.page.common.global.EnergyGlobalUi");
    jobject ui = receiver(env, pools, "getLightControl",
                          "()Lcom/seres/baselib/car/function/lightControl/LightControlFunction;", c);
    jobject lazy = get(env, ui, "playAudioCallback$delegate", "Lkotlin/Lazy;");
    jclass impl = lazy ? load(env, cl, "kotlin.SynchronizedLazyImpl") : NULL;
    if (!impl || !(*env)->IsInstanceOf(env, lazy, impl)) { lg("light: callback not found (listener=%d)", ui != NULL); return; }
    // Штатный геттер сам создаёт Runnable, если фразы ещё не было.
    jobject cur = call(env, ui, "getPlayAudioCallback", "()Ljava/lang/Runnable;");
    jfieldID f = field(env, impl, "_value", "Ljava/lang/Object;");
    jclass th = (*env)->FindClass(env, "java/lang/Thread");
    jmethodID init = exc(env, "Thread") ? NULL : method(env, th, "<init>", "()V");
    jobject noop = init ? (*env)->NewObject(env, th, init) : NULL;
    if (exc(env, "Thread()") || !cur || !f || !noop) { lg("light: callback not readable"); return; }
    if (!(*env)->IsSameObject(env, (*env)->GetObjectField(env, lazy, f), cur)) { lg("light: unexpected Lazy"); return; }
    light_value = f;
    light_orig = (*env)->NewGlobalRef(env, cur);
    light_noop = (*env)->NewGlobalRef(env, noop);
    light_lazy = (*env)->NewGlobalRef(env, lazy);
}

/** «Телефон ещё заряжается»: сигнал приходит в target.phoneForget, поле обычное, его и подменяем. */
static void find_phone(JNIEnv *env, jobject cl) {
    static const char INJ[] = "Lcom/seres/settings/service/manager/impl/WirelessChargeSignal$$DataSourceInject;";
    static const char DATA[] = "Lcom/seres/settings/baseLib/bean/CarDataInt;";
    jclass ic = load(env, cl, "com.seres.settings.service.manager.impl.WirelessChargeSignal$$DataSourceInject");
    jfieldID fi = ic ? (*env)->GetStaticFieldID(env, ic, "instance", INJ) : NULL;
    if (exc(env, "phone.instance") || !fi) return;
    jobject sig = get(env, (*env)->GetStaticObjectField(env, ic, fi), "target",
                      "Lcom/seres/settings/service/manager/impl/WirelessChargeSignal;");
    if (!sig) { lg("phone: signal not created"); return; }
    jfieldID f = field(env, (*env)->GetObjectClass(env, sig), "phoneForget", DATA);
    jobject cur = f ? (*env)->GetObjectField(env, sig, f) : NULL;
    char key[64];
    str(env, call(env, cur, "getKey", "()Ljava/lang/String;"), key, sizeof(key));
    if (strcmp(key, PHONE_KEY)) { lg("phone: unexpected key '%s' - left as is", key); return; }
    jclass dc = (*env)->GetObjectClass(env, cur);
    jmethodID init = method(env, dc, "<init>", "()V"), sk = method(env, dc, "setKey", "(Ljava/lang/String;)V");
    if (!init || !sk) return;
    jobject m = (*env)->NewObject(env, dc, init);
    if (exc(env, "CarDataInt()") || !m) return;
    (*env)->CallVoidMethod(env, m, sk, (*env)->NewStringUTF(env, PHONE_KEY));
    if (exc(env, "setKey")) return;
    // Последнее пришедшее значение: только для журнала «подавлено».
    phone_last = field(env, dc, "mLastSuccessValue", "Ljava/lang/String;");
    phone_change = method(env, dc, "onDataChange", "(Ljava/lang/String;)V");
    phone_field = f;
    phone_orig = (*env)->NewGlobalRef(env, cur);
    phone_mute = (*env)->NewGlobalRef(env, m);
    phone_signal = (*env)->NewGlobalRef(env, sig);
}

static void find(JNIEnv *env, const char *set) {
    jclass at = (*env)->FindClass(env, "android/app/ActivityThread");
    if (exc(env, "ActivityThread") || !at) return;
    jmethodID ca = (*env)->GetStaticMethodID(env, at, "currentApplication", "()Landroid/app/Application;");
    jobject app = exc(env, "currentApplication") || !ca ? NULL : (*env)->CallStaticObjectMethod(env, at, ca);
    if (exc(env, "currentApplication()")) return;
    jobject cl = call(env, app, "getClassLoader", "()Ljava/lang/ClassLoader;");
    if (!cl) { lg("no class loader"); return; }
    if (has(set, "phone") && !phone_signal) find_phone(env, cl);
    if (n_voices && light_lazy) return;
    jclass pc = load(env, cl, "com.seres.baselib.car.impl.FunctionPools");
    if (!pc) return;
    jfieldID cf = (*env)->GetStaticFieldID(env, pc, "Companion", "Lcom/seres/baselib/car/impl/FunctionPools$Companion;");
    if (exc(env, "FunctionPools.Companion") || !cf) return;
    jobject pools = call(env, (*env)->GetStaticObjectField(env, pc, cf), "getInstance",
                         "()Lcom/seres/baselib/car/impl/FunctionPools;");
    if (!pools) return;
    if (!n_voices) find_voices(env, cl, pools);
    if (!light_lazy) find_light(env, cl, pools);
}

/** Поставить [want] в поле, если там другое; 1 - теперь там [want]. */
static int swap(JNIEnv *env, jobject obj, jfieldID f, jobject want, const char *what, int mute) {
    if (!(*env)->IsSameObject(env, (*env)->GetObjectField(env, obj, f), want)) {
        (*env)->SetObjectField(env, obj, f, want);
        lg("%s %s", mute ? "MUTE" : "RESTORE", what);
    }
    return (*env)->IsSameObject(env, (*env)->GetObjectField(env, obj, f), want);
}

/** Привести к набору [set]: выбранное молчит, остальное - как было до хука. */
static void put(JNIEnv *env, const char *set, struct state *s) {
    memset(s, 0, sizeof(*s));
    int seen[N_KNOWN] = { 0 };
    for (int i = 0; i < n_voices; i++) {
        int k = voice[i].known;
        if (k >= 0) seen[k] = 1;
        int mute = has(set, k >= 0 ? KNOWN[k].id : "other");
        jboolean v = mute ? JNI_FALSE : voice[i].orig;
        if ((*env)->GetBooleanField(env, voice[i].bean, f_support) != v) {
            (*env)->SetBooleanField(env, voice[i].bean, f_support, v);
            lg("%s %s %s support=%d", mute ? "MUTE" : "RESTORE", voice[i].id, voice[i].action, (int)v);
        }
        if ((*env)->GetBooleanField(env, voice[i].bean, f_support) != v) s->bad++;
    }
    for (int k = 0; k < N_KNOWN; k++)
        if (!seen[k] && has(set, KNOWN[k].id)) miss(s, KNOWN[k].id);
    if (!n_voices && has(set, "other")) miss(s, "other");
    int light = has(set, "light"), phone = has(set, "phone");
    if (light_lazy)
        s->bad += !swap(env, light_lazy, light_value, light ? light_noop : light_orig, "light EnergyGlobalUi.playAudioCallback raw/open_light_*", light);
    else if (light) miss(s, "light");
    if (!phone_signal) { if (phone) miss(s, "phone"); return; }
    int was = (*env)->IsSameObject(env, (*env)->GetObjectField(env, phone_signal, phone_field), phone_mute);
    s->bad += !swap(env, phone_signal, phone_field, phone ? phone_mute : phone_orig, "phone " PHONE_KEY " raw/remind_phone_forget_*", phone);
    if (!was || phone || !phone_last || !phone_change) return;
    // Повтор того же значения CarDataSourceData не сообщает: без «0», пришедшего при подмене, следующая «1» пропала бы.
    // Саму «1» не передаём - фраза прозвучала бы не к месту.
    jobject last = (*env)->GetObjectField(env, phone_mute, phone_last);
    char v[8];
    str(env, last, v, sizeof(v));
    if (!v[0] || !strcmp(v, "1")) return;
    (*env)->CallVoidMethod(env, phone_orig, phone_change, last);
    exc(env, "onDataChange");
}

/** Записать подавленное «телефон ещё заряжается»; раз в секунду, чтобы не пропустить короткий сигнал. */
static void watch_phone(JNIEnv *env, const char *set) {
    if (!phone_signal || !phone_last || !has(set, "phone")) return;
    char v[8];
    jobject last = (*env)->GetObjectField(env, phone_mute, phone_last);
    str(env, last, v, sizeof(v));
    (*env)->DeleteLocalRef(env, last);
    int now = !strcmp(v, "1");
    if (now && !phone_seen) lg("SUPPRESSED phone " PHONE_KEY "=1");
    phone_seen = now;
}

static JNIEnv *attach(void) {
    void *nh = dlopen(EVO_JNI_LIB, RTLD_NOW);
    jint (*vms)(JavaVM **, jsize, jsize *) = nh ? (jint (*)(JavaVM **, jsize, jsize *))dlsym(nh, "JNI_GetCreatedJavaVMs") : NULL;
    if (!vms) { lg("no JNI_GetCreatedJavaVMs: %s", dlerror()); return NULL; }
    JavaVM *vm = NULL;
    jsize n = 0;
    if (vms(&vm, 1, &n) != JNI_OK || n < 1 || !vm) { lg("no JavaVM"); return NULL; }
    JNIEnv *env = NULL;
    if ((*vm)->AttachCurrentThreadAsDaemon(vm, (void *)&env, NULL) != JNI_OK) { lg("attach failed"); return NULL; }
    return env;
}

static void *loop(void *arg) {
    (void)arg;
    JNIEnv *env = NULL;
    struct state s = { 0, "" };
    char set[SET_MAX] = "0", prev[SET_MAX] = "", cur[SET_MAX];
    int changed = 0, tick = 0, tries = 0;
    for (;;) {
        if (read_set(cur)) {
            if (!strcmp(cur, prev) && strcmp(cur, set)) { memcpy(set, cur, sizeof(set)); changed = 1; tries = 0; }
            memcpy(prev, cur, sizeof(prev));
        }
        int on = set[0] == '1';
        if (!env && on && age_s() >= MIN_AGE_S) {
            env = attach();
            if (!env) { s.bad = 1; beat("-", &s); return NULL; }
        }
        // До первого включения в Java не заходим вовсе.
        if (env && (changed || (on && tick % VERIFY_EVERY == 0))) {
            if ((*env)->PushLocalFrame(env, 512) == 0) {
                // Не нашли - ещё несколько попыток (Настройки могли не дойти до initGlobals), потом молчим.
                if (on && (!n_voices || !light_lazy || (has(set, "phone") && !phone_signal)) && tries < 6) { tries++; find(env, set); }
                put(env, set, &s);
                (*env)->PopLocalFrame(env, NULL);
                if (changed) lg("set=%s bad=%d miss=%s", set, s.bad, s.miss[0] ? s.miss : "-");
                changed = 0;
            } else {
                exc(env, "PushLocalFrame");
            }
        }
        if (env) watch_phone(env, set);
        // Набор ещё не применён - «-»: скрипт ждёт именно свой набор.
        beat(changed || (on && !env) ? "-" : set, &s);
        tick++;
        usleep(1000000);
    }
}

__attribute__((constructor)) static void evo_init(void) {
    logfd = open(EVO_BASE "/logs/car-voice.log", O_WRONLY | O_APPEND);
    flagfd = open(EVO_BASE "/run/car-voice.on", O_RDONLY);
    alivefd = open(EVO_ALIVE, O_WRONLY | O_CREAT, 0644);
    lg("init ver=%d pid=%d uid=%d flag=%d alive=%d age=%ld", HOOK_VER, (int)getpid(), (int)getuid(), flagfd, alivefd, age_s());
    pthread_t th;
    if (pthread_create(&th, NULL, loop, NULL) == 0) pthread_detach(th);
    else lg("pthread_create failed");
}
