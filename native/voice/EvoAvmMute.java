import android.content.Context;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Голос автопарковки (docs/MUTE-VOICE.md): громкость 0 плееру, которым com.seres.avm произносит фразу.
 *
 * В процесс камеры ничего не загружается: громкость ставится снаружи через IPlayer этого плеера. Фразы («парковка
 * начата», «отпустите тормоз», «приостановлена») отсюда не различить, поэтому глушатся только вместе.
 * Каждая фраза - новый MediaPlayer, так что после выключения следующая звучит сама; играющему возвращаем 1.
 * Начало клипа (сигнал до речи) может проскочить: о плеере узнаём, когда он уже начал играть.
 *
 * Запуск (evo-avmvoice-apply.sh): runcon u:r:shell:s0 app_process /system/bin EvoAvmMute run <флаг> <журнал> <версия>.
 * Собирается и d8, и dx, поэтому без лямбд. Только ASCII в строках вывода.
 */
public final class EvoAvmMute {
    /** Совпадает с VERSION в evo-avmvoice-apply.sh. */
    static final String VERSION = "v1";
    private static final String HOST = "com.seres.avm";
    private static final int STARTED = 2;
    /** AudioPlaybackConfiguration.PLAYER_TYPE_JAM_MEDIAPLAYER. */
    private static final int MEDIA_PLAYER = 2;
    private static final long LOG_MAX = 64 * 1024;

    private static File logFile;
    private static Method getPid;
    private static Method getPiid;
    private static Method getState;
    private static Method getType;
    private static Method getProxy;

    /** piid -> плеер, которому поставлен 0. */
    private static final HashMap<Integer, Object> muted = new HashMap<Integer, Object>();
    private static boolean stopped = false;

    public static void main(String[] args) {
        int rc = 0;
        try {
            if (args.length == 4 && "run".equals(args[0])) {
                logFile = new File(args[2]);
                run(new File(args[1]));
            } else {
                System.out.println("usage: EvoAvmMute run <flag> <log> <version>");
                rc = 2;
            }
        } catch (Throwable t) {
            Throwable c = t;
            while (c.getCause() != null && c.getCause() != c) c = c.getCause();
            System.out.println("VOICE_FAIL " + c);
            log("fatal " + c);
            rc = 1;
        }
        System.exit(rc);
    }

    /** Только речь автопарковки: её процесс, MediaPlayer, назначение 1000. */
    static boolean target(String proc, int type, String attr) {
        return HOST.equals(proc) && type == MEDIA_PLAYER && attr.contains("usage=USAGE_EMERGENCY");
    }

    private static void run(final File flag) throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
        Class<?> k = AudioPlaybackConfiguration.class;
        getPid = k.getMethod("getClientPid");
        getPiid = k.getMethod("getPlayerInterfaceId");
        getState = k.getMethod("getPlayerState");
        getType = k.getMethod("getPlayerType");
        getProxy = k.getMethod("getPlayerProxy");
        final AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        // Без MODIFY_AUDIO_ROUTING список приходит обезличенным, и плееров в нём нет.
        for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations())
            if (num(getPid, c) <= 0) throw new IllegalStateException("player list is anonymized: no MODIFY_AUDIO_ROUTING");
        HandlerThread ht = new HandlerThread("evo-avm-voice", android.os.Process.THREAD_PRIORITY_AUDIO);
        ht.start();
        AudioManager.AudioPlaybackCallback cb = new AudioManager.AudioPlaybackCallback() {
            @Override
            public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> l) {
                watch(l);
            }
        };
        am.registerAudioPlaybackCallback(cb, new Handler(ht.getLooper()));
        log("installed " + VERSION + " pid=" + android.os.Process.myPid() + " uid=" + android.os.Process.myUid());
        watch(am.getActivePlaybackConfigurations());
        int off = 0;
        // Две проверки подряд: `>` на миг обнуляет файл.
        while (off < 2) {
            Thread.sleep(2000L);
            off = "on".equals(first(flag)) ? 0 : off + 1;
        }
        am.unregisterAudioPlaybackCallback(cb);
        restore();
        log("stopped");
        ht.quit();
    }

    private static void watch(List<AudioPlaybackConfiguration> l) {
        synchronized (muted) {
            if (stopped) return;
            HashMap<Integer, Object> alive = new HashMap<Integer, Object>();
            for (AudioPlaybackConfiguration c : l) {
                try {
                    if (num(getState, c) != STARTED) continue;
                    String proc = proc(num(getPid, c));
                    if (!HOST.equals(proc)) continue;
                    String attr = String.valueOf(c.getAudioAttributes());
                    int piid = num(getPiid, c);
                    int type = num(getType, c);
                    if (!target(proc, type, attr)) continue;
                    Object p = muted.get(piid);
                    if (p == null) {
                        p = getProxy.invoke(c);
                        if (p != null) volume(p, 0f);
                        log((p == null ? "MISS " : "MUTE ") + HOST + " piid=" + piid + " " + attr.replace("AudioAttributes: ", ""));
                    }
                    if (p != null) alive.put(piid, p);
                } catch (Throwable t) {
                    log("MISS " + HOST + " " + (t.getCause() == null ? t : t.getCause()));
                }
            }
            muted.clear();
            muted.putAll(alive);
        }
    }

    private static void restore() {
        synchronized (muted) {
            stopped = true;
            for (Iterator<Map.Entry<Integer, Object>> i = muted.entrySet().iterator(); i.hasNext(); ) {
                Map.Entry<Integer, Object> e = i.next();
                try {
                    volume(e.getValue(), 1f);
                    log("RESTORE " + HOST + " piid=" + e.getKey());
                } catch (Throwable t) {
                    log("restore error " + t);
                }
            }
            muted.clear();
        }
    }

    private static void volume(Object proxy, float v) throws Exception {
        proxy.getClass().getMethod("setVolume", float.class).invoke(proxy, v);
    }

    private static int num(Method m, Object o) throws Exception {
        return ((Integer) m.invoke(o)).intValue();
    }

    private static String proc(int pid) {
        try {
            FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline");
            try {
                byte[] b = new byte[256];
                int n = in.read(b);
                int e = 0;
                while (e < n && b[e] != 0) e++;
                return e == 0 ? "?" : new String(b, 0, e, "UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String first(File f) {
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            try {
                String s = r.readLine();
                return s == null ? "" : s.trim();
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return "";
        }
    }

    private static synchronized void log(String s) {
        if (logFile == null) return;
        try {
            FileWriter w = new FileWriter(logFile, logFile.length() < LOG_MAX);
            try {
                w.write(new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date()) + " " + s + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
