// EvoCoverHook - нативный хук для com.seres.media.listen (arm64): читает активную
// локальную медиа-сессию (MediaSessionManager) и наполняет штатную карточку
// PlayStateManager (source 90): MediaInfo + LiveData currentPlayMedia/currentSource/
// currentMinibarMedia/playStateMap. Без внешних инжекторов.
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

// NDK sysroot в этом окружении без pthread.h/time.h — минимальные объявления.
extern int pthread_create(pthread_t *thread, const void *attr, void *(*start)(void *), void *arg);
extern int pthread_detach(pthread_t thread);
struct evo_timespec { long tv_sec; long tv_nsec; };
extern int clock_gettime(int clk_id, struct evo_timespec *tp);
#define EVO_CLOCK_MONOTONIC 1

#define TAG_SRC 90
#define KEY_TITLE "android.media.metadata.TITLE"
#define KEY_ARTIST "android.media.metadata.ARTIST"
#define KEY_ALBUM "android.media.metadata.ALBUM"
#define KEY_DURATION "android.media.metadata.DURATION"
#define KEY_DISPLAY_TITLE "android.media.metadata.DISPLAY_TITLE"
#define KEY_DISPLAY_SUBTITLE "android.media.metadata.DISPLAY_SUBTITLE"
#define KEY_DISPLAY_DESC "android.media.metadata.DISPLAY_DESCRIPTION"
#define KEY_ALBUM_ARTIST "android.media.metadata.ALBUM_ARTIST"
#define KEY_ALBUM_ART_URI "android.media.metadata.ALBUM_ART_URI"
#define KEY_ART_URI "android.media.metadata.ART_URI"
#define KEY_DISPLAY_ICON_URI "android.media.metadata.DISPLAY_ICON_URI"
#define KEY_ALBUM_ART "android.media.metadata.ALBUM_ART"
#define KEY_ART "android.media.metadata.ART"
#define KEY_DISPLAY_ICON "android.media.metadata.DISPLAY_ICON"

static int logfd = -1;
static int flagfd = -1;
static int hidefd = -1;
static int alivefd = -1;
static volatile int running = 0;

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

/** Секунды с загрузки включая suspend — как /proc/uptime (для cover.alive). */
static long long now_boot_sec(void) {
    struct evo_timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (long long)ts.tv_sec;
}

static int flag_on(void) {
    if (flagfd < 0) return 0;
    char b[4];
    memset(b, 0, sizeof(b));
    ssize_t n = pread(flagfd, b, sizeof(b) - 1, 0);
    return n > 0 && b[0] == '1';
}

static int flag_hide(void) {
    if (hidefd < 0) return 0;
    char b[4];
    memset(b, 0, sizeof(b));
    ssize_t n = pread(hidefd, b, sizeof(b) - 1, 0);
    return n > 0 && b[0] == '1';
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

static jclass load_class(JNIEnv *env, jobject cl, const char *name) {
    jclass clc = (*env)->GetObjectClass(env, cl);
    jmethodID lc = (*env)->GetMethodID(env, clc, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jclass res = NULL;
    if (lc) {
        jstring nm = (*env)->NewStringUTF(env, name);
        res = (jclass)(*env)->CallObjectMethod(env, cl, lc, nm);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); res = NULL; }
        if (nm) (*env)->DeleteLocalRef(env, nm);
    }
    if (clc) (*env)->DeleteLocalRef(env, clc);
    if (res) {
        // loadClass returns a local ref; promote to global for reuse
        jclass g = (jclass)(*env)->NewGlobalRef(env, res);
        (*env)->DeleteLocalRef(env, res);
        return g;
    }
    return NULL;
}

static int get_meta_str(JNIEnv *env, jobject md, jmethodID gs, const char *key, char *out, size_t cap) {
    out[0] = 0;
    if (!md || !gs) return 0;
    jstring k = (*env)->NewStringUTF(env, key);
    jstring v = (jstring)(*env)->CallObjectMethod(env, md, gs, k);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); v = NULL; }
    if (v) jstr(env, v, out, cap);
    if (v) (*env)->DeleteLocalRef(env, v);
    if (k) (*env)->DeleteLocalRef(env, k);
    return out[0] != 0;
}

static long long get_meta_long(JNIEnv *env, jobject md, jmethodID gl, const char *key) {
    if (!md || !gl) return 0;
    jstring k = (*env)->NewStringUTF(env, key);
    jlong v = (*env)->CallLongMethod(env, md, gl, k);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); v = 0; }
    if (k) (*env)->DeleteLocalRef(env, k);
    return (long long)v;
}

static jobject get_meta_bitmap(JNIEnv *env, jobject md, jmethodID gb, const char *key) {
    if (!md || !gb) return NULL;
    jstring k = (*env)->NewStringUTF(env, key);
    jobject bmp = (*env)->CallObjectMethod(env, md, gb, k);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); bmp = NULL; }
    if (k) (*env)->DeleteLocalRef(env, k);
    return bmp;
}

struct ids {
    jobject app;
    jobject msm;
    jobject cl;
    jclass c_psm, c_mi, c_list, c_ctrl, c_ps, c_md, c_md_desc, c_bmp, c_compress, c_file, c_fos, c_integer, c_hashmap, c_player_state, c_string;
    jmethodID get_active_sessions, list_size, list_get;
    jmethodID ctrl_get_pkg, ctrl_get_ps, ctrl_get_md;
    jmethodID ps_get_state;
    jmethodID md_get_string, md_get_long, md_get_bitmap, md_get_desc;
    jmethodID desc_get_icon_uri, desc_get_icon_bitmap, uri_to_string;
    jmethodID mi_init, mi_set_source, mi_set_title, mi_set_artist, mi_set_album, mi_set_cover, mi_set_id, mi_set_dur, mi_get_source;
    jmethodID psm_get_instance;
    jfieldID f_psm_play_media, f_psm_source, f_psm_minibar, f_psm_playstate;
    /** Фолбэк для playStateMap, если в новой сборке сменился тип поля: java.lang.reflect.Field. */
    jobject refl_psm_playstate;
    jmethodID field_get;
    jmethodID integer_valueof;
    jmethodID map_put, map_notify, map_remove;
    jmethodID hashmap_init, hashmap_putall;
    jobject player_playing;
    jmethodID bmp_compress, bmp_recycle;
    jobject png_format;
    jmethodID file_init, file_abspath, fos_init, os_close;
    jfieldID f_int_high;
};

/** Ищет поле по имени без фиксированного JNI-типа; pending-исключения очищает. */
static jobject field_by_name(JNIEnv *env, jclass cls, const char *name, jmethodID *get_out) {
    if (!cls || !name) return NULL;
    jclass c_class = (*env)->FindClass(env, "java/lang/Class");
    if (!c_class) { (*env)->ExceptionClear(env); return NULL; }
    jmethodID m = (*env)->GetMethodID(env, c_class, "getDeclaredField", "(Ljava/lang/String;)Ljava/lang/reflect/Field;");
    if ((*env)->ExceptionCheck(env) || !m) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, c_class);
        return NULL;
    }
    jstring jn = (*env)->NewStringUTF(env, name);
    jobject f = jn ? (*env)->CallObjectMethod(env, cls, m, jn) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); f = NULL; }
    if (jn) (*env)->DeleteLocalRef(env, jn);
    if (!f) { (*env)->DeleteLocalRef(env, c_class); return NULL; }
    jclass c_fld = (*env)->FindClass(env, "java/lang/reflect/Field");
    jobject res = NULL;
    if (c_fld) {
        jmethodID sa = (*env)->GetMethodID(env, c_fld, "setAccessible", "(Z)V");
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); sa = NULL; }
        if (sa) {
            (*env)->CallVoidMethod(env, f, sa, JNI_TRUE);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        }
        jmethodID fg = (*env)->GetMethodID(env, c_fld, "get", "(Ljava/lang/Object;)Ljava/lang/Object;");
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); fg = NULL; }
        if (fg && get_out) {
            jobject g = (*env)->NewGlobalRef(env, f);
            if (g) { *get_out = fg; res = g; }
        }
        (*env)->DeleteLocalRef(env, c_fld);
    } else {
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, f);
    (*env)->DeleteLocalRef(env, c_class);
    return res;
}

/** Пишет в hook-лог объявленные поля класса: поможет собрать версионный доступ. */
static void dump_fields(JNIEnv *env, jclass cls, const char *tag) {
    if (!cls) return;
    jclass c_class = (*env)->FindClass(env, "java/lang/Class");
    if (!c_class) { (*env)->ExceptionClear(env); return; }
    jmethodID gf = (*env)->GetMethodID(env, c_class, "getDeclaredFields", "()[Ljava/lang/reflect/Field;");
    if ((*env)->ExceptionCheck(env) || !gf) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, c_class);
        return;
    }
    jobjectArray arr = (jobjectArray)(*env)->CallObjectMethod(env, cls, gf);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); arr = NULL; }
    if (!arr) { (*env)->DeleteLocalRef(env, c_class); return; }
    jclass c_fld = (*env)->FindClass(env, "java/lang/reflect/Field");
    if (!c_fld) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, arr);
        (*env)->DeleteLocalRef(env, c_class);
        return;
    }
    jmethodID gn = (*env)->GetMethodID(env, c_fld, "getName", "()Ljava/lang/String;");
    jmethodID gt = (*env)->GetMethodID(env, c_fld, "getType", "()Ljava/lang/Class;");
    jmethodID cn = (*env)->GetMethodID(env, c_class, "getName", "()Ljava/lang/String;");
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); gn = gt = cn = NULL; }
    jsize n = (*env)->GetArrayLength(env, arr);
    for (jsize i = 0; i < n && i < 64 && gn && gt && cn; i++) {
        jobject f = (*env)->GetObjectArrayElement(env, arr, i);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); continue; }
        jobject jn = (*env)->CallObjectMethod(env, f, gn);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); jn = NULL; }
        jobject tc = (*env)->CallObjectMethod(env, f, gt);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); tc = NULL; }
        jobject jt = tc ? (*env)->CallObjectMethod(env, tc, cn) : NULL;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); jt = NULL; }
        char nb[128], tb[128];
        jstr(env, (jstring)jn, nb, sizeof(nb));
        jstr(env, (jstring)jt, tb, sizeof(tb));
        lg("%s field %s type %s", tag ? tag : "class", nb, tb);
        if (jt) (*env)->DeleteLocalRef(env, jt);
        if (tc) (*env)->DeleteLocalRef(env, tc);
        if (jn) (*env)->DeleteLocalRef(env, jn);
        (*env)->DeleteLocalRef(env, f);
    }
    (*env)->DeleteLocalRef(env, c_fld);
    (*env)->DeleteLocalRef(env, arr);
    (*env)->DeleteLocalRef(env, c_class);
}

static jobject get_obj_field(JNIEnv *env, jobject obj, jfieldID fid, jobject refl, jmethodID getter) {
    if (fid) {
        jobject v = (*env)->GetObjectField(env, obj, fid);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return NULL; }
        return v;
    }
    if (refl && getter) {
        jobject v = (*env)->CallObjectMethod(env, refl, getter, obj);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return NULL; }
        return v;
    }
    return NULL;
}

static int init_ids(JNIEnv *env, struct ids *I) {
    memset(I, 0, sizeof(*I));
    void *nh = dlopen("/apex/com.android.art/lib64/libnativehelper.so", RTLD_NOW);
    if (!nh) { lg("dlopen nativehelper failed: %s", dlerror()); return 0; }
    jint (*get_vms)(JavaVM **, jsize, jsize *) =
        (jint (*)(JavaVM **, jsize, jsize *))dlsym(nh, "JNI_GetCreatedJavaVMs");
    if (!get_vms) { lg("no JNI_GetCreatedJavaVMs"); return 0; }
    JavaVM *vm = NULL;
    jsize n = 0;
    if (get_vms(&vm, 1, &n) != JNI_OK || !vm) { lg("no JavaVM"); return 0; }
    JNIEnv *e = NULL;
    if ((*vm)->GetEnv(vm, (void **)&e, JNI_VERSION_1_6) != JNI_OK) {
        if ((*vm)->AttachCurrentThread(vm, &e, NULL) != JNI_OK || !e) { lg("attach failed"); return 0; }
    }
    jclass at = (*env)->FindClass(env, "android/app/ActivityThread");
    if (!at) { clear_exc(env, "FindClass ActivityThread"); return 0; }
    jmethodID ca = (*env)->GetStaticMethodID(env, at, "currentApplication", "()Landroid/app/Application;");
    jobject app = ca ? (*env)->CallStaticObjectMethod(env, at, ca) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); app = NULL; }
    if (!app) { lg("currentApplication=null"); return 0; }
    I->app = (*env)->NewGlobalRef(env, app);
    (*env)->DeleteLocalRef(env, app);
    (*env)->DeleteLocalRef(env, at);

    jclass ac = (*env)->GetObjectClass(env, I->app);
    jmethodID gcl = (*env)->GetMethodID(env, ac, "getClassLoader", "()Ljava/lang/ClassLoader;");
    jobject cl = gcl ? (*env)->CallObjectMethod(env, I->app, gcl) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); cl = NULL; }
    if (!cl) { lg("classloader=null"); return 0; }
    I->cl = (*env)->NewGlobalRef(env, cl);
    (*env)->DeleteLocalRef(env, cl);

    jmethodID gss_c = (*env)->GetMethodID(env, ac, "getSystemService", "(Ljava/lang/String;)Ljava/lang/Object;");
    jstring msm_name = (*env)->NewStringUTF(env, "media_session");
    jobject msm = gss_c ? (*env)->CallObjectMethod(env, I->app, gss_c, msm_name) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); msm = NULL; }
    if (!msm) { lg("MediaSessionManager=null"); return 0; }
    I->msm = (*env)->NewGlobalRef(env, msm);
    (*env)->DeleteLocalRef(env, msm);
    (*env)->DeleteLocalRef(env, msm_name);
    // cache getCacheDir / etc. later via app class methods

    I->c_psm = load_class(env, I->cl, "com.seres.media.common.app.PlayStateManager");
    I->c_mi = load_class(env, I->cl, "com.seres.multimediaservice.lib.data.MediaInfo");
    I->c_list = load_class(env, I->cl, "java.util.List");
    I->c_ctrl = load_class(env, I->cl, "android.media.session.MediaController");
    I->c_ps = load_class(env, I->cl, "android.media.session.PlaybackState");
    I->c_md = load_class(env, I->cl, "android.media.MediaMetadata");
    I->c_md_desc = load_class(env, I->cl, "android.media.MediaDescription");
    I->c_bmp = load_class(env, I->cl, "android.graphics.Bitmap");
    I->c_compress = load_class(env, I->cl, "android.graphics.Bitmap$CompressFormat");
    I->c_file = load_class(env, I->cl, "java.io.File");
    I->c_fos = load_class(env, I->cl, "java.io.FileOutputStream");
    I->c_integer = load_class(env, I->cl, "java.lang.Integer");
    I->c_hashmap = load_class(env, I->cl, "java.util.HashMap");
    I->c_player_state = load_class(env, I->cl, "com.seres.media.common.app.state.PlayerState");
    I->c_string = load_class(env, I->cl, "java.lang.String");
    if (!I->c_psm || !I->c_mi) { lg("load app classes failed psm=%p mi=%p", I->c_psm, I->c_mi); return 0; }

    jclass c_msm = (*env)->GetObjectClass(env, I->msm);
    I->get_active_sessions = (*env)->GetMethodID(env, c_msm, "getActiveSessions",
            "(Landroid/content/ComponentName;)Ljava/util/List;");
    (*env)->DeleteLocalRef(env, c_msm);
    I->list_size = (*env)->GetMethodID(env, I->c_list, "size", "()I");
    I->list_get = (*env)->GetMethodID(env, I->c_list, "get", "(I)Ljava/lang/Object;");
    I->ctrl_get_pkg = (*env)->GetMethodID(env, I->c_ctrl, "getPackageName", "()Ljava/lang/String;");
    I->ctrl_get_ps = (*env)->GetMethodID(env, I->c_ctrl, "getPlaybackState", "()Landroid/media/session/PlaybackState;");
    I->ctrl_get_md = (*env)->GetMethodID(env, I->c_ctrl, "getMetadata", "()Landroid/media/MediaMetadata;");
    I->ps_get_state = (*env)->GetMethodID(env, I->c_ps, "getState", "()I");
    I->md_get_string = (*env)->GetMethodID(env, I->c_md, "getString", "(Ljava/lang/String;)Ljava/lang/String;");
    I->md_get_long = (*env)->GetMethodID(env, I->c_md, "getLong", "(Ljava/lang/String;)J");
    I->md_get_bitmap = (*env)->GetMethodID(env, I->c_md, "getBitmap", "(Ljava/lang/String;)Landroid/graphics/Bitmap;");
    I->md_get_desc = (*env)->GetMethodID(env, I->c_md, "getDescription", "()Landroid/media/MediaDescription;");
    if (I->c_md_desc) {
        I->desc_get_icon_uri = (*env)->GetMethodID(env, I->c_md_desc, "getIconUri", "()Landroid/net/Uri;");
        I->desc_get_icon_bitmap = (*env)->GetMethodID(env, I->c_md_desc, "getIconBitmap", "()Landroid/graphics/Bitmap;");
    }
    jclass c_uri = (*env)->FindClass(env, "android/net/Uri");
    if (c_uri) {
        I->uri_to_string = (*env)->GetMethodID(env, c_uri, "toString", "()Ljava/lang/String;");
        (*env)->DeleteLocalRef(env, c_uri);
    }
    clear_exc(env, "uri class");

    I->mi_init = (*env)->GetMethodID(env, I->c_mi, "<init>", "()V");
    I->mi_set_source = (*env)->GetMethodID(env, I->c_mi, "setMediaSource", "(I)V");
    I->mi_set_title = (*env)->GetMethodID(env, I->c_mi, "setTitle", "(Ljava/lang/String;)V");
    I->mi_set_artist = (*env)->GetMethodID(env, I->c_mi, "setArtist", "(Ljava/lang/String;)V");
    I->mi_set_album = (*env)->GetMethodID(env, I->c_mi, "setAlbumName", "(Ljava/lang/String;)V");
    I->mi_set_cover = (*env)->GetMethodID(env, I->c_mi, "setCoverUrl", "(Ljava/lang/String;)V");
    I->mi_set_id = (*env)->GetMethodID(env, I->c_mi, "setId", "(Ljava/lang/String;)V");
    I->mi_set_dur = (*env)->GetMethodID(env, I->c_mi, "setDuration", "(J)V");
    I->mi_get_source = (*env)->GetMethodID(env, I->c_mi, "getMediaSource", "()I");

    I->psm_get_instance = (*env)->GetStaticMethodID(env, I->c_psm, "getInstance",
            "()Lcom/seres/media/common/app/PlayStateManager;");
    I->f_psm_play_media = (*env)->GetFieldID(env, I->c_psm, "currentPlayMedia", "Landroidx/lifecycle/a0;");
    if (!I->f_psm_play_media) clear_exc(env, "field currentPlayMedia");
    I->f_psm_source = (*env)->GetFieldID(env, I->c_psm, "currentSource", "Landroidx/lifecycle/a0;");
    if (!I->f_psm_source) clear_exc(env, "field currentSource");
    I->f_psm_minibar = (*env)->GetFieldID(env, I->c_psm, "currentMinibarMedia", "Landroidx/lifecycle/a0;");
    if (!I->f_psm_minibar) clear_exc(env, "field currentMinibarMedia");
    I->f_psm_playstate = (*env)->GetFieldID(env, I->c_psm, "playStateMap", "Led/c;");
    if (!I->f_psm_playstate) {
        clear_exc(env, "field playStateMap");
        // Новая сборка SeresMediaListen могла сменить тип LiveData-поля: ищем по имени
        // через reflection, а не падаем NoSuchFieldError'ом в следующем JNI-вызове.
        I->refl_psm_playstate = field_by_name(env, I->c_psm, "playStateMap", &I->field_get);
        if (I->refl_psm_playstate) {
            lg("PlayStateManager.playStateMap resolved via reflection");
        } else {
            lg("PlayStateManager.playStateMap not found; fields follow");
            dump_fields(env, I->c_psm, "PlayStateManager");
        }
    }
    if (!I->f_psm_play_media || !I->f_psm_source || !I->f_psm_minibar ||
            (!I->f_psm_playstate && !I->refl_psm_playstate)) {
        clear_exc(env, "PlayStateManager fields missing");
        lg("PlayStateManager fields missing: media=%p src=%p mini=%p map=%p refl=%p",
           I->f_psm_play_media, I->f_psm_source, I->f_psm_minibar, I->f_psm_playstate,
           I->refl_psm_playstate);
        return 0;
    }
    I->integer_valueof = (*env)->GetStaticMethodID(env, I->c_integer, "valueOf", "(I)Ljava/lang/Integer;");
    I->map_put = (*env)->GetMethodID(env, I->c_hashmap, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    I->map_remove = (*env)->GetMethodID(env, I->c_hashmap, "remove", "(Ljava/lang/Object;)Ljava/lang/Object;");
    I->hashmap_init = (*env)->GetMethodID(env, I->c_hashmap, "<init>", "()V");
    // putAll is declared on HashMap / AbstractMap; use HashMap class
    I->hashmap_putall = (*env)->GetMethodID(env, I->c_hashmap, "putAll", "(Ljava/util/Map;)V");
    if ((*env)->ExceptionCheck(env)) {
        // Без этих ID цикл позже вызвал бы NULL-метод: лучше честный повтор init_ids.
        clear_exc(env, "map/integer ids");
        return 0;
    }
    // Класс PlayerState мог исчезнуть в новой сборке хоста: GetStaticFieldID(NULL) — краш, не ошибка.
    if (I->c_player_state) {
        jfieldID f_playing = (*env)->GetStaticFieldID(env, I->c_player_state, "PLAYING",
                "Lcom/seres/media/common/app/state/PlayerState;");
        if (!f_playing) clear_exc(env, "field PlayerState.PLAYING");
        jobject pp = f_playing ? (*env)->GetStaticObjectField(env, I->c_player_state, f_playing) : NULL;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); pp = NULL; }
        if (pp) {
            I->player_playing = (*env)->NewGlobalRef(env, pp);
            (*env)->DeleteLocalRef(env, pp);
        }
    } else {
        clear_exc(env, "class PlayerState");
        lg("PlayerState class missing");
    }

    if (!I->c_compress) {
        clear_exc(env, "class CompressFormat");
        lg("Bitmap$CompressFormat class missing");
        return 0;
    }
    jmethodID fpng = (*env)->GetStaticMethodID(env, I->c_compress, "valueOf", "(Ljava/lang/String;)Landroid/graphics/Bitmap$CompressFormat;");
    if (!fpng) clear_exc(env, "CompressFormat.valueOf");
    if (fpng) {
        jstring s = (*env)->NewStringUTF(env, "PNG");
        jobject o = s ? (*env)->CallStaticObjectMethod(env, I->c_compress, fpng, s) : NULL;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); o = NULL; }
        if (o) {
            I->png_format = (*env)->NewGlobalRef(env, o);
            (*env)->DeleteLocalRef(env, o);
        }
        if (s) (*env)->DeleteLocalRef(env, s);
    }
    if (!I->png_format) {
        // fallback: getstatic field PNG
        jfieldID f = (*env)->GetStaticFieldID(env, I->c_compress, "PNG", "Landroid/graphics/Bitmap$CompressFormat;");
        if (!f) clear_exc(env, "field CompressFormat.PNG");
        if (f) {
            jobject o = (*env)->GetStaticObjectField(env, I->c_compress, f);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); o = NULL; }
            if (o) {
                I->png_format = (*env)->NewGlobalRef(env, o);
                (*env)->DeleteLocalRef(env, o);
            }
        }
    }
    I->bmp_compress = (*env)->GetMethodID(env, I->c_bmp, "compress",
            "(Landroid/graphics/Bitmap$CompressFormat;ILjava/io/OutputStream;)Z");
    I->bmp_recycle = (*env)->GetMethodID(env, I->c_bmp, "recycle", "()V");
    I->file_init = (*env)->GetMethodID(env, I->c_file, "<init>", "(Ljava/io/File;Ljava/lang/String;)V");
    I->file_abspath = (*env)->GetMethodID(env, I->c_file, "getAbsolutePath", "()Ljava/lang/String;");
    I->fos_init = (*env)->GetMethodID(env, I->c_fos, "<init>", "(Ljava/io/File;)V");
    // OutputStream.close is on java.io.OutputStream superclass; FileOutputStream inherits it
    I->os_close = NULL;
    // Не отдаём «готово» с pending exception (NoSuchMethodError из GetMethodID выше):
    // следующий JNI-вызов в цикле упал бы на нём.
    if ((*env)->ExceptionCheck(env)) {
        clear_exc(env, "init_ids tail");
        return 0;
    }
    return 1;
}

static int is_playing(int st) {
    return st == 3 || st == 4 || st == 5 || st == 6 || st == 8 || st == 9 || st == 10;
}

static int is_stock_pkg(const char *pkg) {
    if (!pkg || !*pkg) return 1;
    if (strcmp(pkg, "com.android.bluetooth") == 0) return 1;
    return strncmp(pkg, "com.seres.", 10) == 0;
}

static int rank_pkg(const char *pkg) {
    if (strcmp(pkg, "YandexMusicLite.KorenskoyR") == 0 || strcmp(pkg, "ru.yandex.music") == 0) return 0;
    if (strcmp(pkg, "ru.kinopoisk") == 0 || strcmp(pkg, "ru.kinopoisk.tv") == 0 ||
        strcmp(pkg, "com.kinopoisk") == 0 || strstr(pkg, "kinopoisk")) return 1;
    return 2;
}

static void resolve_meta(JNIEnv *env, jobject md, struct ids *I, char *title, size_t tcap,
                         char *artist, size_t acap, char *album, size_t alcap, long long *dur) {
    title[0] = artist[0] = album[0] = 0;
    *dur = 0;
    if (!md) return;
    get_meta_str(env, md, I->md_get_string, KEY_TITLE, title, tcap);
    if (!title[0]) get_meta_str(env, md, I->md_get_string, KEY_DISPLAY_TITLE, title, tcap);
    get_meta_str(env, md, I->md_get_string, KEY_ARTIST, artist, acap);
    if (!artist[0]) get_meta_str(env, md, I->md_get_string, KEY_DISPLAY_SUBTITLE, artist, acap);
    if (!artist[0]) get_meta_str(env, md, I->md_get_string, KEY_DISPLAY_DESC, artist, acap);
    if (!artist[0]) get_meta_str(env, md, I->md_get_string, KEY_ALBUM_ARTIST, artist, acap);
    if (strcmp(artist, title) == 0) artist[0] = 0;
    get_meta_str(env, md, I->md_get_string, KEY_ALBUM, album, alcap);
    *dur = get_meta_long(env, md, I->md_get_long, KEY_DURATION);
}

static void normalize_uri(const char *in, char *out, size_t cap) {
    out[0] = 0;
    if (!in || !*in) return;
    char buf[1024];
    snprintf(buf, sizeof(buf), "%s", in);
    size_t len = strlen(buf);
    if (len > 2 && strcmp(buf + len - 2, "%%") == 0) {
        buf[len - 2] = 0;
        strncat(buf, "400x400", sizeof(buf) - strlen(buf) - 1);
    }
    if (strncmp(buf, "//", 2) == 0) {
        snprintf(out, cap, "https:%s", buf);
    } else if (strncmp(buf, "http://", 7) == 0 || strncmp(buf, "https://", 8) == 0 ||
               strncmp(buf, "file://", 7) == 0) {
        snprintf(out, cap, "%s", buf);
    } else if (strchr(buf, ':') == NULL && strchr(buf, '.') != NULL && strchr(buf, '/') != NULL) {
        // «host/path» без схемы (встречается у плееров) — считаем https.
        snprintf(out, cap, "https://%s", buf);
    } else {
        out[0] = 0;
    }
}

static int save_bitmap(JNIEnv *env, struct ids *I, jobject bmp, char *out, size_t cap);

static int decode_content_bitmap(JNIEnv *env, struct ids *I, const char *uri, char *out, size_t cap) {
    out[0] = 0;
    if (!uri || !*uri) return 0;
    jclass uriC = (*env)->FindClass(env, "android/net/Uri");
    jclass bfC = (*env)->FindClass(env, "android/graphics/BitmapFactory");
    if (!uriC || !bfC) { clear_exc(env, "FindClass uri/bf"); if (uriC) (*env)->DeleteLocalRef(env, uriC); if (bfC) (*env)->DeleteLocalRef(env, bfC); return 0; }
    jmethodID parse = (*env)->GetStaticMethodID(env, uriC, "parse", "(Ljava/lang/String;)Landroid/net/Uri;");
    jmethodID decode = (*env)->GetStaticMethodID(env, bfC, "decodeStream", "(Ljava/io/InputStream;)Landroid/graphics/Bitmap;");
    jstring us = (*env)->NewStringUTF(env, uri);
    jobject u = parse ? (*env)->CallStaticObjectMethod(env, uriC, parse, us) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); u = NULL; }
    jobject is = NULL;
    if (u) {
        jclass ac = (*env)->GetObjectClass(env, I->app);
        jmethodID gcr = (*env)->GetMethodID(env, ac, "getContentResolver", "()Landroid/content/ContentResolver;");
        jobject cr = gcr ? (*env)->CallObjectMethod(env, I->app, gcr) : NULL;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); cr = NULL; }
        if (cr) {
            jclass crc = (*env)->GetObjectClass(env, cr);
            jmethodID open = (*env)->GetMethodID(env, crc, "openInputStream", "(Landroid/net/Uri;)Ljava/io/InputStream;");
            if (open) is = (*env)->CallObjectMethod(env, cr, open, u);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); is = NULL; }
            (*env)->DeleteLocalRef(env, crc);
            (*env)->DeleteLocalRef(env, cr);
        }
        (*env)->DeleteLocalRef(env, ac);
    }
    jobject bmp = NULL;
    if (is && decode) {
        bmp = (*env)->CallStaticObjectMethod(env, bfC, decode, is);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); bmp = NULL; }
        jclass isc = (*env)->GetObjectClass(env, is);
        jmethodID close = (*env)->GetMethodID(env, isc, "close", "()V");
        if (close) (*env)->CallVoidMethod(env, is, close);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, isc);
    }
    if (bmp) {
        save_bitmap(env, I, bmp, out, cap);
        if (I->bmp_recycle) {
            (*env)->CallVoidMethod(env, bmp, I->bmp_recycle);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, bmp);
    }
    if (is) (*env)->DeleteLocalRef(env, is);
    if (u) (*env)->DeleteLocalRef(env, u);
    if (us) (*env)->DeleteLocalRef(env, us);
    (*env)->DeleteLocalRef(env, uriC);
    (*env)->DeleteLocalRef(env, bfC);
    return out[0] != 0;
}

static int save_bitmap(JNIEnv *env, struct ids *I, jobject bmp, char *out, size_t cap) {
    out[0] = 0;
    if (!bmp || !I->bmp_compress || !I->png_format) return 0;
    jclass ac = (*env)->GetObjectClass(env, I->app);
    jmethodID gdir = (*env)->GetMethodID(env, ac, "getCacheDir", "()Ljava/io/File;");
    jobject dir = gdir ? (*env)->CallObjectMethod(env, I->app, gdir) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); dir = NULL; }
    if (!dir) { (*env)->DeleteLocalRef(env, ac); return 0; }
    static int seq = 0;
    char name[64];
    seq++;
    snprintf(name, sizeof(name), "evodeck_cover_%d_%d.png", (int)getpid(), seq);
    jstring jn = (*env)->NewStringUTF(env, name);
    jobject f = (*env)->NewObject(env, I->c_file, I->file_init, dir, jn);
    jobject fos = f ? (*env)->NewObject(env, I->c_fos, I->fos_init, f) : NULL;
    if (!fos || (*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        lg("save_bitmap open failed");
        if (fos) (*env)->DeleteLocalRef(env, fos);
        if (f) (*env)->DeleteLocalRef(env, f);
        if (jn) (*env)->DeleteLocalRef(env, jn);
        (*env)->DeleteLocalRef(env, dir);
        (*env)->DeleteLocalRef(env, ac);
        return 0;
    }
    jboolean ok = (*env)->CallBooleanMethod(env, bmp, I->bmp_compress, I->png_format, 100, fos);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); ok = 0; }
    // close via OutputStream class method
    jclass osc = (*env)->GetObjectClass(env, fos);
    jmethodID close = (*env)->GetMethodID(env, osc, "close", "()V");
    if (close) (*env)->CallVoidMethod(env, fos, close);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); }
    (*env)->DeleteLocalRef(env, osc);
    if (ok) {
        jstring abs = (jstring)(*env)->CallObjectMethod(env, f, I->file_abspath);
        char path[512];
        if (abs) jstr(env, abs, path, sizeof(path));
        if (abs) (*env)->DeleteLocalRef(env, abs);
        if (path[0]) snprintf(out, cap, "file://%s", path);
        // Держим только последний файл: старый URL не должен совпасть с новым.
        static char prev_path[512] = "";
        if (path[0]) {
            if (prev_path[0] && strcmp(prev_path, path) != 0) unlink(prev_path);
            snprintf(prev_path, sizeof(prev_path), "%s", path);
        }
    }
    (*env)->DeleteLocalRef(env, fos);
    (*env)->DeleteLocalRef(env, f);
    (*env)->DeleteLocalRef(env, jn);
    (*env)->DeleteLocalRef(env, dir);
    (*env)->DeleteLocalRef(env, ac);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    return out[0] != 0;
}

static int meta_uri_to_cover(JNIEnv *env, struct ids *I, const char *raw, char *cover, size_t cap) {
    cover[0] = 0;
    if (!raw || !*raw) return 0;
    normalize_uri(raw, cover, cap);
    if (cover[0]) return 1;
    if (strncmp(raw, "content://", 10) == 0 || strncmp(raw, "android.resource://", 19) == 0) {
        return decode_content_bitmap(env, I, raw, cover, cap);
    }
    return 0;
}

/**
 * Обложка сессии: http/file URI -> Bitmap из метаданных -> content:// / android.resource://
 * через ContentResolver -> MediaDescription.iconUri/iconBitmap (видеоплееры, Кинопоиск).
 */
static int resolve_cover(JNIEnv *env, struct ids *I, jobject md, char *cover, size_t cap, int log_miss) {
    cover[0] = 0;
    if (!md) return 0;
    const char *uris[3] = { KEY_ALBUM_ART_URI, KEY_ART_URI, KEY_DISPLAY_ICON_URI };
    char desc_uri[1024];
    desc_uri[0] = 0;
    jobject desc = NULL;
    if (I->md_get_desc) {
        desc = (*env)->CallObjectMethod(env, md, I->md_get_desc);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); desc = NULL; }
    }
    if (desc && I->desc_get_icon_uri) {
        jobject u = (*env)->CallObjectMethod(env, desc, I->desc_get_icon_uri);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); u = NULL; }
        if (u) {
            if (I->uri_to_string) {
                jstring us = (jstring)(*env)->CallObjectMethod(env, u, I->uri_to_string);
                if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); us = NULL; }
                if (us) { jstr(env, us, desc_uri, sizeof(desc_uri)); (*env)->DeleteLocalRef(env, us); }
            }
            (*env)->DeleteLocalRef(env, u);
        }
    }
    for (int u = 0; u < 4 && !cover[0]; u++) {
        char raw[1024];
        raw[0] = 0;
        if (u < 3) get_meta_str(env, md, I->md_get_string, uris[u], raw, sizeof(raw));
        else snprintf(raw, sizeof(raw), "%s", desc_uri);
        if (raw[0] && meta_uri_to_cover(env, I, raw, cover, cap)) break;
    }
    if (!cover[0]) {
        const char *bkeys[3] = { KEY_ALBUM_ART, KEY_ART, KEY_DISPLAY_ICON };
        for (int b = 0; b < 4 && !cover[0]; b++) {
            jobject bmp = NULL;
            if (b < 3) bmp = get_meta_bitmap(env, md, I->md_get_bitmap, bkeys[b]);
            else if (desc && I->desc_get_icon_bitmap) {
                bmp = (*env)->CallObjectMethod(env, desc, I->desc_get_icon_bitmap);
                if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); bmp = NULL; }
            }
            if (bmp) {
                save_bitmap(env, I, bmp, cover, cap);
                (*env)->DeleteLocalRef(env, bmp);
            }
        }
    }
    if (desc) (*env)->DeleteLocalRef(env, desc);
    if (!cover[0] && log_miss) {
        char keys[512];
        keys[0] = 0;
        jclass c = (*env)->GetObjectClass(env, md);
        jmethodID ks = c ? (*env)->GetMethodID(env, c, "keySet", "()Ljava/util/Set;") : NULL;
        jobject set = ks ? (*env)->CallObjectMethod(env, md, ks) : NULL;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); set = NULL; }
        if (set) {
            jclass sc = (*env)->GetObjectClass(env, set);
            jmethodID ts = sc ? (*env)->GetMethodID(env, sc, "toString", "()Ljava/lang/String;") : NULL;
            jstring s = ts ? (jstring)(*env)->CallObjectMethod(env, set, ts) : NULL;
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); s = NULL; }
            if (s) { jstr(env, s, keys, sizeof(keys)); (*env)->DeleteLocalRef(env, s); }
            if (sc) (*env)->DeleteLocalRef(env, sc);
            (*env)->DeleteLocalRef(env, set);
        }
        if (c) (*env)->DeleteLocalRef(env, c);
        lg("cover miss keys=%s", keys);
    }
    return cover[0] != 0;
}

static void ldata_post(JNIEnv *env, jobject ld, jobject value) {
    if (!ld) return;
    jclass c = (*env)->GetObjectClass(env, ld);
    jmethodID m = (*env)->GetMethodID(env, c, "n", "(Ljava/lang/Object;)V");
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); m = NULL; }
    if (m) {
        (*env)->CallVoidMethod(env, ld, m, value);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); }
    }
    (*env)->DeleteLocalRef(env, c);
}

static jobject ldata_get(JNIEnv *env, jobject ld) {
    if (!ld) return NULL;
    jclass c = (*env)->GetObjectClass(env, ld);
    jmethodID m = (*env)->GetMethodID(env, c, "f", "()Ljava/lang/Object;");
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); m = NULL; }
    jobject v = m ? (*env)->CallObjectMethod(env, ld, m) : NULL;
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); v = NULL; }
    (*env)->DeleteLocalRef(env, c);
    return v;
}

static jobject map_without(JNIEnv *env, struct ids *I, jobject oldMap, jobject addKey, jobject addVal, int removeTagSrc) {
    jobject nm = (*env)->NewObject(env, I->c_hashmap, I->hashmap_init);
    if (!nm) return NULL;
    if (oldMap && I->hashmap_putall) {
        (*env)->CallVoidMethod(env, nm, I->hashmap_putall, oldMap);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); }
    }
    if (removeTagSrc && I->map_remove) {
        jobject k = (*env)->CallStaticObjectMethod(env, I->c_integer, I->integer_valueof, (jint)TAG_SRC);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); k = NULL; }
        if (k) {
            { jobject _o = (*env)->CallObjectMethod(env, nm, I->map_remove, k); if (_o) (*env)->DeleteLocalRef(env, _o); }
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            (*env)->DeleteLocalRef(env, k);
        }
    }
    if (addKey && addVal) {
        { jobject _o = (*env)->CallObjectMethod(env, nm, I->map_put, addKey, addVal); if (_o) (*env)->DeleteLocalRef(env, _o); }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    return nm;
}

static void clear_source(JNIEnv *env, struct ids *I) {
    jobject psm = (*env)->CallStaticObjectMethod(env, I->c_psm, I->psm_get_instance);
    if ((*env)->ExceptionCheck(env) || !psm) { if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env); return; }
    jobject ldMedia = (*env)->GetObjectField(env, psm, I->f_psm_play_media);
    jobject cur = ldata_get(env, ldMedia);
    int shouldClear = 0;
    if (cur) {
        jint src = (*env)->CallIntMethod(env, cur, I->mi_get_source);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); src = -1; }
        shouldClear = (src == TAG_SRC);
        (*env)->DeleteLocalRef(env, cur);
    }
    if (!shouldClear) {
        if (ldMedia) (*env)->DeleteLocalRef(env, ldMedia);
        (*env)->DeleteLocalRef(env, psm);
        return;
    }
    ldata_post(env, ldMedia, NULL);
    jobject ldSrc = (*env)->GetObjectField(env, psm, I->f_psm_source);
    if (ldSrc) {
        jobject neg = (*env)->CallStaticObjectMethod(env, I->c_integer, I->integer_valueof, (jint)-1);
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); neg = NULL; }
        ldata_post(env, ldSrc, neg);
        if (neg) (*env)->DeleteLocalRef(env, neg);
        (*env)->DeleteLocalRef(env, ldSrc);
    }
    jobject ldMini = (*env)->GetObjectField(env, psm, I->f_psm_minibar);
    if (ldMini) {
        jobject old = ldata_get(env, ldMini);
        jobject nm = map_without(env, I, old, NULL, NULL, 1);
        if (nm) { ldata_post(env, ldMini, nm); (*env)->DeleteLocalRef(env, nm); }
        if (old) (*env)->DeleteLocalRef(env, old);
        (*env)->DeleteLocalRef(env, ldMini);
    }
    jobject ldPs = get_obj_field(env, psm, I->f_psm_playstate, I->refl_psm_playstate, I->field_get);
    if (ldPs) {
        jobject old = ldata_get(env, ldPs);
        jobject nm = map_without(env, I, old, NULL, NULL, 1);
        if (nm) { ldata_post(env, ldPs, nm); (*env)->DeleteLocalRef(env, nm); }
        if (old) (*env)->DeleteLocalRef(env, old);
        (*env)->DeleteLocalRef(env, ldPs);
    }
    if (ldMedia) (*env)->DeleteLocalRef(env, ldMedia);
    (*env)->DeleteLocalRef(env, psm);
    lg("cleared source 90");
}

static void push_track(JNIEnv *env, struct ids *I, const char *pkg, const char *title,
                       const char *artist, const char *album, const char *cover, long long dur, int logIt) {
    jobject info = (*env)->NewObject(env, I->c_mi, I->mi_init);
    if (!info) { clear_exc(env, "MediaInfo init"); return; }
    (*env)->CallVoidMethod(env, info, I->mi_set_source, (jint)TAG_SRC);
    jstring s = (*env)->NewStringUTF(env, title && *title ? title : "");
    (*env)->CallVoidMethod(env, info, I->mi_set_title, s);
    (*env)->DeleteLocalRef(env, s);
    s = (*env)->NewStringUTF(env, artist ? artist : "");
    (*env)->CallVoidMethod(env, info, I->mi_set_artist, s);
    (*env)->DeleteLocalRef(env, s);
    if (album && *album) {
        s = (*env)->NewStringUTF(env, album);
        (*env)->CallVoidMethod(env, info, I->mi_set_album, s);
        (*env)->DeleteLocalRef(env, s);
    }
    if (cover && *cover) {
        s = (*env)->NewStringUTF(env, cover);
        (*env)->CallVoidMethod(env, info, I->mi_set_cover, s);
        (*env)->DeleteLocalRef(env, s);
    }
    s = (*env)->NewStringUTF(env, pkg ? pkg : "");
    (*env)->CallVoidMethod(env, info, I->mi_set_id, s);
    (*env)->DeleteLocalRef(env, s);
    if (dur > 0) (*env)->CallVoidMethod(env, info, I->mi_set_dur, (jlong)dur);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lg("push mediaInfo setters exc"); }

    jobject psm = (*env)->CallStaticObjectMethod(env, I->c_psm, I->psm_get_instance);
    if ((*env)->ExceptionCheck(env) || !psm) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (info) (*env)->DeleteLocalRef(env, info);
        return;
    }
    jobject src = (*env)->CallStaticObjectMethod(env, I->c_integer, I->integer_valueof, (jint)TAG_SRC);
    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); src = NULL; }
    jobject ldMedia = (*env)->GetObjectField(env, psm, I->f_psm_play_media);
    if (ldMedia) { ldata_post(env, ldMedia, info); (*env)->DeleteLocalRef(env, ldMedia); }
    jobject ldSrc = (*env)->GetObjectField(env, psm, I->f_psm_source);
    if (ldSrc) { ldata_post(env, ldSrc, src); (*env)->DeleteLocalRef(env, ldSrc); }
    jobject ldMini = (*env)->GetObjectField(env, psm, I->f_psm_minibar);
    if (ldMini) {
        jobject old = ldata_get(env, ldMini);
        jobject nm = map_without(env, I, old, src, info, 0);
        if (nm) { ldata_post(env, ldMini, nm); (*env)->DeleteLocalRef(env, nm); }
        if (old) (*env)->DeleteLocalRef(env, old);
        (*env)->DeleteLocalRef(env, ldMini);
    }
    jobject ldPs = get_obj_field(env, psm, I->f_psm_playstate, I->refl_psm_playstate, I->field_get);
    if (ldPs) {
        jobject old = ldata_get(env, ldPs);
        jobject nm = map_without(env, I, old, src, I->player_playing, 0);
        if (nm) { ldata_post(env, ldPs, nm); (*env)->DeleteLocalRef(env, nm); }
        if (old) (*env)->DeleteLocalRef(env, old);
        (*env)->DeleteLocalRef(env, ldPs);
    }
    if (src) (*env)->DeleteLocalRef(env, src);
    if (info) (*env)->DeleteLocalRef(env, info);
    (*env)->DeleteLocalRef(env, psm);
    if (logIt) {
        lg("push pkg=%s title=%s artist=%s cover=%s", pkg ? pkg : "", title ? title : "",
           artist ? artist : "", cover && *cover ? cover : "none");
    }
}

static void free_ids(JNIEnv *env, struct ids *I) {
    if (!I) return;
#define EVO_DEL(field) if (I->field) { (*env)->DeleteGlobalRef(env, I->field); I->field = NULL; }
    EVO_DEL(app); EVO_DEL(msm); EVO_DEL(cl);
    EVO_DEL(c_psm); EVO_DEL(c_mi); EVO_DEL(c_list); EVO_DEL(c_ctrl); EVO_DEL(c_ps);
    EVO_DEL(c_md); EVO_DEL(c_md_desc); EVO_DEL(c_bmp); EVO_DEL(c_compress); EVO_DEL(c_file);
    EVO_DEL(c_fos); EVO_DEL(c_integer); EVO_DEL(c_hashmap); EVO_DEL(c_player_state); EVO_DEL(c_string);
    EVO_DEL(refl_psm_playstate); EVO_DEL(player_playing); EVO_DEL(png_format);
#undef EVO_DEL
    memset(I, 0, sizeof(*I));
}

/* Скрывает/возвращает корневую карточку media.listen 240x232 (как gt_coverhook.c):
 * alpha=0/1 без изменения visibility и логики процесса. */
static void apply_hide(JNIEnv *env, int hide) {
    if ((*env)->PushLocalFrame(env, 32) != 0) return;
    jclass wmg = (*env)->FindClass(env, "android/view/WindowManagerGlobal");
    jclass listCls = (*env)->FindClass(env, "java/util/ArrayList");
    jclass viewCls = (*env)->FindClass(env, "android/view/View");
    jclass lpCls = (*env)->FindClass(env, "android/view/WindowManager$LayoutParams");
    if (wmg && listCls && viewCls && lpCls && !(*env)->ExceptionCheck(env)) {
        jmethodID getInstance = (*env)->GetStaticMethodID(env, wmg, "getInstance",
                "()Landroid/view/WindowManagerGlobal;");
        jfieldID fViews = (*env)->GetFieldID(env, wmg, "mViews", "Ljava/util/ArrayList;");
        jmethodID listSize = (*env)->GetMethodID(env, listCls, "size", "()I");
        jmethodID listGet = (*env)->GetMethodID(env, listCls, "get", "(I)Ljava/lang/Object;");
        jmethodID getLp = (*env)->GetMethodID(env, viewCls, "getLayoutParams",
                "()Landroid/view/ViewGroup$LayoutParams;");
        jmethodID getAlpha = (*env)->GetMethodID(env, viewCls, "getAlpha", "()F");
        jmethodID setAlpha = (*env)->GetMethodID(env, viewCls, "setAlpha", "(F)V");
        jfieldID fW = (*env)->GetFieldID(env, lpCls, "width", "I");
        jfieldID fH = (*env)->GetFieldID(env, lpCls, "height", "I");
        if (getInstance && fViews && listSize && listGet && getLp && getAlpha && setAlpha && fW && fH &&
                !(*env)->ExceptionCheck(env)) {
            jobject inst = (*env)->CallStaticObjectMethod(env, wmg, getInstance);
            if (inst && !(*env)->ExceptionCheck(env)) {
                jobject views = (*env)->GetObjectField(env, inst, fViews);
                if (views && !(*env)->ExceptionCheck(env)) {
                    jint sz = (*env)->CallIntMethod(env, views, listSize);
                    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); sz = 0; }
                    float want = hide ? 0.0f : 1.0f;
                    for (jint i = 0; i < sz; i++) {
                        jobject v = (*env)->CallObjectMethod(env, views, listGet, i);
                        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); v = NULL; }
                        if (!v) continue;
                        jobject lp = (*env)->CallObjectMethod(env, v, getLp);
                        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); lp = NULL; }
                        if (lp) {
                            jint w = (*env)->GetIntField(env, lp, fW);
                            jint h = (*env)->GetIntField(env, lp, fH);
                            if (!(*env)->ExceptionCheck(env) && w == 240 && h == 232) {
                                jfloat a = (*env)->CallFloatMethod(env, v, getAlpha);
                                if (!(*env)->ExceptionCheck(env) &&
                                        (hide ? (a > 0.01f) : (a < 0.99f))) {
                                    (*env)->CallVoidMethod(env, v, setAlpha, want);
                                    (*env)->ExceptionClear(env);
                                }
                                (*env)->ExceptionClear(env);
                            }
                            (*env)->DeleteLocalRef(env, lp);
                        }
                        (*env)->DeleteLocalRef(env, v);
                    }
                    (*env)->DeleteLocalRef(env, views);
                }
                (*env)->DeleteLocalRef(env, inst);
            }
        }
    }
    (*env)->ExceptionClear(env);
    (*env)->PopLocalFrame(env, NULL);
}

static void *loop_thread(void *arg) {
    (void)arg;
    struct ids I;
    JNIEnv *env = NULL;
    JavaVM *vm = NULL;
    void *nh = dlopen("/apex/com.android.art/lib64/libnativehelper.so", RTLD_NOW);
    if (!nh) { lg("thread dlopen failed"); return NULL; }
    jint (*get_vms)(JavaVM **, jsize, jsize *) =
        (jint (*)(JavaVM **, jsize, jsize *))dlsym(nh, "JNI_GetCreatedJavaVMs");
    if (!get_vms) { lg("thread no get_vms"); return NULL; }
    jsize n = 0;
    if (get_vms(&vm, 1, &n) != JNI_OK || !vm) { lg("thread no vm"); return NULL; }
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK || !env) { lg("thread attach failed"); return NULL; }
    }
    // currentApplication() может быть ещё null на раннем старте хоста: пробуем,
    // пока не получится (иначе .so остаётся в maps, а обложка молча не работает).
    int ready = 0;
    while (running && !ready) {
        // Свой local frame на попытку: при постоянном отказе init_ids промежуточные local refs
        // (классы, строки, объекты) иначе копились бы в таблице этого attached-потока.
        // Всё, что init_ids оставляет в I, — global refs/ID, PopLocalFrame их не трогает.
        int framed = (*env)->PushLocalFrame(env, 64) == 0;
        if (!framed) clear_exc(env, "init_ids PushLocalFrame");
        ready = init_ids(env, &I);
        clear_exc(env, "init_ids retry");
        if (framed) (*env)->PopLocalFrame(env, NULL);
        if (!ready) {
            apply_hide(env, flag_hide());
            free_ids(env, &I);
            // heartbeat, чтобы хранитель не считал хук мёртвым и не перезапускал media.listen.
            if (alivefd >= 0) {
                char ab[32];
                int an = snprintf(ab, sizeof(ab), "%lld\n", now_boot_sec());
                lseek(alivefd, 0, SEEK_SET);
                (void)!write(alivefd, ab, (size_t)an);
                (void)ftruncate(alivefd, an);
            }
            lg("init_ids failed, retry in 5s");
            sleep(5);
        }
    }
    if (!ready) return NULL;
    lg("thread ready flag=%d psm=%p", flag_on(), I.c_psm);

    char lastKey[1024] = "";
    char lastMetaKey[768] = "";
    char lastCover[1024] = "";
    char lastChosen[256] = "";
    long long lastPush = 0;
    long long lastCoverAt = 0;
    int wasOn = 0;
    int lastState = -1;
    while (running) {
        if (alivefd >= 0) {
            char ab[32];
            int an = snprintf(ab, sizeof(ab), "%lld\n", now_boot_sec());
            lseek(alivefd, 0, SEEK_SET);
            (void)!write(alivefd, ab, (size_t)an);
            (void)ftruncate(alivefd, an);
        }
        if (flagfd < 0) flagfd = open("/data/local/tmp/evodeck/run/cover.on", O_RDONLY);
        if (hidefd < 0) hidefd = open("/data/local/tmp/evodeck/run/cover.hide", O_RDONLY);
        int hide = flag_hide();
        apply_hide(env, hide);
        int on = flag_on();
        if (!on) {
            if (wasOn) {
                if ((*env)->PushLocalFrame(env, 16) == 0) {
                    clear_source(env, &I);
                    (*env)->PopLocalFrame(env, NULL);
                } else {
                    clear_source(env, &I);
                    (*env)->ExceptionClear(env);
                }
                lastKey[0] = 0;
                lastMetaKey[0] = 0;
                lastCover[0] = 0;
                lastCoverAt = 0;
                lastChosen[0] = 0;
                lastState = -1;
            }
            wasOn = 0;
            usleep(hide ? 700000 : 2000000);
            continue;
        }
        wasOn = 1;
        if ((*env)->PushLocalFrame(env, 64) != 0) { usleep(1000000); continue; }
        jobject list = (*env)->CallObjectMethod(env, I.msm, I.get_active_sessions, (jobject)NULL);
        if ((*env)->ExceptionCheck(env) || !list) {
            (*env)->ExceptionClear(env);
            (*env)->PopLocalFrame(env, NULL);
            usleep(1000000);
            continue;
        }
        jclass lc = (*env)->GetObjectClass(env, list);
        jmethodID lsize = (*env)->GetMethodID(env, lc, "size", "()I");
        jmethodID lget = (*env)->GetMethodID(env, lc, "get", "(I)Ljava/lang/Object;");
        jint cnt = lsize ? (*env)->CallIntMethod(env, list, lsize) : 0;
        if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); cnt = 0; }
        int bestLocalPlaying = -1, bestLocalPlayingRank = 99;
        int bestLocalAny = -1, bestLocalAnyRank = 99;
        int lastChosenIdx = -1;
        int stockPlaying = 0, stockMeta = 0;
        int lastIdx = -1;
        for (int i = 0; i < cnt && i < 30 && lget; i++) {
            jobject ctl = (*env)->CallObjectMethod(env, list, lget, i);
            if ((*env)->ExceptionCheck(env) || !ctl) { if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env); continue; }
            jobject pj = (*env)->CallObjectMethod(env, ctl, I.ctrl_get_pkg);
            char pkg[256];
            jstr(env, (jstring)pj, pkg, sizeof(pkg));
            if (pj) (*env)->DeleteLocalRef(env, pj);
            int st = -1;
            jobject ps = (*env)->CallObjectMethod(env, ctl, I.ctrl_get_ps);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); ps = NULL; }
            if (ps) {
                st = (int)(*env)->CallIntMethod(env, ps, I.ps_get_state);
                if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); st = -1; }
                (*env)->DeleteLocalRef(env, ps);
            }
            jobject md = (*env)->CallObjectMethod(env, ctl, I.ctrl_get_md);
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); md = NULL; }
            char title[256], artist[256], album[256], cover[1024];
            long long dur = 0;
            resolve_meta(env, md, &I, title, sizeof(title), artist, sizeof(artist), album, sizeof(album), &dur);
            int hasMeta = title[0] || artist[0];
            if (is_stock_pkg(pkg)) {
                if (is_playing(st)) stockPlaying = 1;
                if (hasMeta) stockMeta = 1;
            } else if (hasMeta) {
                int r = rank_pkg(pkg);
                if (lastChosen[0] && strcmp(pkg, lastChosen) == 0) lastChosenIdx = i;
                if (is_playing(st)) {
                    if (bestLocalPlaying < 0 || r < bestLocalPlayingRank) {
                        bestLocalPlaying = i; bestLocalPlayingRank = r;
                    }
                }
                if (bestLocalAny < 0 || r < bestLocalAnyRank) {
                    bestLocalAny = i; bestLocalAnyRank = r;
                }
            }
            if (md) (*env)->DeleteLocalRef(env, md);
            (*env)->DeleteLocalRef(env, ctl);
        }
        int chosen = -1;
        int chosenState = -1;
        if (bestLocalPlaying >= 0) {
            chosen = bestLocalPlaying;
        } else if (!stockPlaying && bestLocalAny >= 0) {
            // На паузе держим тот же источник, что показывали (Кинопоиск не
            // перебивается фоновой паузой Яндекс Музыки); пауза BT-музыки с
            // метаданными не блокирует локальный источник.
            chosen = lastChosenIdx >= 0 ? lastChosenIdx : bestLocalAny;
        }
        (void)lastIdx;
        if (chosen >= 0) {
            jobject ctl = lget ? (*env)->CallObjectMethod(env, list, lget, chosen) : NULL;
            if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); ctl = NULL; }
            if (ctl) {
                jobject pj = (*env)->CallObjectMethod(env, ctl, I.ctrl_get_pkg);
                char pkg[256], title[256], artist[256], album[256], cover[1024];
                jstr(env, (jstring)pj, pkg, sizeof(pkg));
                if (pj) (*env)->DeleteLocalRef(env, pj);
                snprintf(lastChosen, sizeof(lastChosen), "%s", pkg);
                jobject ps = (*env)->CallObjectMethod(env, ctl, I.ctrl_get_ps);
                if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); ps = NULL; }
                if (ps) {
                    chosenState = (int)(*env)->CallIntMethod(env, ps, I.ps_get_state);
                    if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); chosenState = -1; }
                    (*env)->DeleteLocalRef(env, ps);
                }
                jobject md = (*env)->CallObjectMethod(env, ctl, I.ctrl_get_md);
                if ((*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); md = NULL; }
                long long dur = 0;
                resolve_meta(env, md, &I, title, sizeof(title), artist, sizeof(artist), album, sizeof(album), &dur);
                char metaKey[768];
                snprintf(metaKey, sizeof(metaKey), "%s|%s|%s|%s|%lld", pkg, title, artist, album, dur);
                long long now = now_ms();
                int trackChanged = strcmp(metaKey, lastMetaKey) != 0;
                if (trackChanged) {
                    snprintf(lastMetaKey, sizeof(lastMetaKey), "%s", metaKey);
                    lastCover[0] = 0;
                    lastCoverAt = 0;
                }
                cover[0] = 0;
                // Тяжёлое декодирование content:///Bitmap — не чаще раза в 5 с (и сразу при смене трека).
                int needCover = trackChanged || (!lastCover[0] && (lastCoverAt <= 0 || now - lastCoverAt >= 5000));
                if (needCover) {
                    resolve_cover(env, &I, md, cover, sizeof(cover), trackChanged || lastCoverAt <= 0);
                    snprintf(lastCover, sizeof(lastCover), "%s", cover);
                    lastCoverAt = now;
                } else {
                    snprintf(cover, sizeof(cover), "%s", lastCover);
                }
                if (md) (*env)->DeleteLocalRef(env, md);
                char key[1024];
                snprintf(key, sizeof(key), "%s|%s|%s|%s|%s", pkg, title, artist, album, cover);
                if (strcmp(key, lastKey) != 0 || chosenState != lastState) {
                    push_track(env, &I, pkg, title, artist, album, cover, dur, 1);
                    snprintf(lastKey, sizeof(lastKey), "%s", key);
                    lastPush = now;
                    lastState = chosenState;
                }
                (*env)->DeleteLocalRef(env, ctl);
            }
        } else {
            // Нет локального активного трека (или играет штатный BT): убираем
            // source 90, чтобы штатная карточка показала активный источник (BT).
            if (lastKey[0]) {
                clear_source(env, &I);
                lastKey[0] = 0;
                lastMetaKey[0] = 0;
                lastCover[0] = 0;
                lastChosen[0] = 0;
                lastState = -1;
            }
        }
        if (lc) (*env)->DeleteLocalRef(env, lc);
        (*env)->PopLocalFrame(env, NULL);
        int sleepUs = (bestLocalPlaying >= 0) ? 1000000 : (chosen >= 0 ? 3000000 : 5000000);
        usleep(sleepUs);
    }
    lg("thread exit");
    return NULL;
}

__attribute__((constructor)) static void evo_init(void) {
    if (access("/data/local/tmp/evodeck/run/script-log.on", F_OK) == 0) {
        logfd = open("/data/local/tmp/evodeck/logs/coverhook.log", O_WRONLY | O_CREAT | O_APPEND, 0666);
    }
    flagfd = open("/data/local/tmp/evodeck/run/cover.on", O_RDONLY);
    hidefd = open("/data/local/tmp/evodeck/run/cover.hide", O_RDONLY);
    alivefd = open("/dev/evodeck/cover.alive", O_WRONLY | O_CREAT | O_TRUNC, 0666);
    lg("init pid=%d uid=%d flagfd=%d hidefd=%d alivefd=%d", (int)getpid(), (int)getuid(), flagfd, hidefd, alivefd);
    running = 1;
    pthread_t th;
    if (pthread_create(&th, NULL, loop_thread, NULL) == 0) {
        pthread_detach(th);
    } else {
        lg("pthread_create failed");
    }
}
