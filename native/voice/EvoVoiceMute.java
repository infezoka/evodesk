import android.content.Context;
import android.media.AudioAttributes;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * «Заглушить голос ассистента», наблюдатель (docs/MUTE-VOICE.md): пишет, какой процесс и каким плеером говорит.
 *
 * Ничего не глушит, и вызовов громкости здесь быть не должно (MuteVoicePlanTest проверяет исходник и собранный dex).
 * Голос процесса Настроек — это и «включите свет», и «не открывайте дверь» при машине сзади (DOW), а Android отдаёт
 * только процесс, назначение и тип плеера, не файл и не текст. Надёжно отличить их нельзя, поэтому звучит всё.
 *
 * Запуск (evo-voice-apply.sh): runcon u:r:shell:s0 app_process /system/bin EvoVoiceMute run <флаг> <журнал> <версия>.
 * Домен shell обязателен: из su колбэки system_server не доходят (как у EvoKeys).
 *   run  — наблюдать, пока в файле-флаге «on»;
 *   list — напечатать плееры и разряд каждого.
 *
 * Собирается и d8, и dx, поэтому без лямбд. Только ASCII в строках вывода.
 */
public final class EvoVoiceMute {
    /** Совпадает с VERSION в evo-voice-apply.sh: помощника другой версии скрипт останавливает. */
    static final String VERSION = "v2";
    /** Процессы, которые говорят от имени машины. */
    static final String[] CAR = {"com.seres.settings", "com.seres.voicecontrol"};
    /** Назначения предупреждений и вызовов. */
    static final String[] CRITICAL = {
        "USAGE_EMERGENCY", "USAGE_SAFETY", "USAGE_VEHICLE_STATUS", "USAGE_ALARM", "USAGE_VOICE_COMMUNICATION",
        "USAGE_NOTIFICATION", "USAGE_ANNOUNCEMENT", "USAGE_CALL_ASSISTANT", "USAGE_ASSISTANCE_SONIFICATION"
    };
    private static final int STARTED = 2;
    private static final long LOG_MAX = 96 * 1024;

    private static File logFile;
    private static Method getPid;
    private static Method getUid;
    private static Method getPiid;
    private static Method getState;
    private static Method getType;

    /** piid, которые сейчас играют: в журнал идёт только начало звука. */
    private static final HashSet<Integer> playing = new HashSet<Integer>();

    public static void main(String[] args) {
        String cmd = args.length > 0 ? args[0] : "";
        int rc = 0;
        try {
            if ("list".equals(cmd)) {
                AudioManager am = audio();
                for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations()) System.out.println("VOICE_PLAYER " + describe(c));
                System.out.println("VOICE_END");
            } else if ("run".equals(cmd) && args.length == 4) {
                logFile = new File(args[2]);
                run(new File(args[1]));
            } else {
                System.out.println("usage: EvoVoiceMute list | run <flag> <log> <version>");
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

    /**
     * Разряд звука для журнала; громкость не зависит от него.
     * WARN — машина, назначение предупреждения; CAR — машина, речь или клип, отличить предупреждение нельзя;
     * PLAIN — машина, прочий звук; SEEN — речь другого процесса; SKIP — не интересно.
     */
    static String decide(String proc, String attr) {
        boolean critical = false;
        for (String u : CRITICAL) if (attr.contains("usage=" + u)) critical = true;
        boolean voice = attr.contains("usage=USAGE_MEDIA_AUDITION") || attr.contains("usage=USAGE_ASSISTANT ")
            || attr.contains("usage=USAGE_ASSISTANCE_ACCESSIBILITY") || attr.contains("usage=USAGE_ASSISTANCE_NAVIGATION_GUIDANCE")
            || attr.contains("content=CONTENT_TYPE_SPEECH");
        for (String t : CAR) if (proc.equals(t) || proc.startsWith(t + ":")) return critical ? "WARN" : voice ? "CAR" : "PLAIN";
        return voice ? "SEEN" : "SKIP";
    }

    private static AudioManager audio() throws Exception {
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
        Class<?> k = AudioPlaybackConfiguration.class;
        getPid = k.getMethod("getClientPid");
        getUid = k.getMethod("getClientUid");
        getPiid = k.getMethod("getPlayerInterfaceId");
        getState = k.getMethod("getPlayerState");
        getType = k.getMethod("getPlayerType");
        return (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    }

    private static void run(final File flag) throws Exception {
        final AudioManager am = audio();
        // Без MODIFY_AUDIO_ROUTING список приходит обезличенным (pid -1): кто говорит, не узнать.
        for (AudioPlaybackConfiguration c : am.getActivePlaybackConfigurations())
            if (num(getPid, c) <= 0) throw new IllegalStateException("player list is anonymized: no MODIFY_AUDIO_ROUTING");
        HandlerThread ht = new HandlerThread("evo-voice", android.os.Process.THREAD_PRIORITY_BACKGROUND);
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
        log("stopped");
        ht.quit();
    }

    private static void watch(List<AudioPlaybackConfiguration> l) {
        synchronized (playing) {
            HashSet<Integer> alive = new HashSet<Integer>();
            for (AudioPlaybackConfiguration c : l) {
                try {
                    int piid = num(getPiid, c);
                    if (num(getState, c) != STARTED) continue;
                    alive.add(piid);
                    if (!playing.add(piid)) continue;
                    String line = describe(c);
                    if (!line.endsWith("SKIP")) log(line);
                } catch (Throwable t) {
                    log("player error " + t);
                }
            }
            playing.retainAll(alive);
        }
    }

    private static int num(Method m, Object o) throws Exception {
        return ((Integer) m.invoke(o)).intValue();
    }

    private static String describe(AudioPlaybackConfiguration c) throws Exception {
        int pid = num(getPid, c);
        AudioAttributes a = c.getAudioAttributes();
        String proc = proc(pid);
        return "proc=" + proc + " uid=" + num(getUid, c) + " pid=" + pid + " piid=" + num(getPiid, c) + " type=" + num(getType, c)
            + " state=" + num(getState, c) + " " + String.valueOf(a).replace("AudioAttributes: ", "") + " -> " + decide(proc, String.valueOf(a));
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
