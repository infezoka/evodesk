import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Общий межпроцессный реестр SELinux-hold (docs/SELINUX-HOLD.md); тот же протокол, что
 * evo_se_open/evo_enforce_restore в evo-common.sh и SelinuxHoldPolicy в EvoDeck.
 *
 * Владелец permissive — каталог /dev/evodeck-hold/evo-inject-*.lock с pid внутри. Маркеры:
 * owed — владелец сам снял Enforcing; done — permissive ему уже не нужен.
 * meta — «uptime взятия, с» и starttime процесса: возраст не зависит от настенных часов,
 * а чужой процесс с тем же pid не сойдёт за владельца.
 * evo-enforce-deferred — долг «вернуть Enforcing»: гасит последний живой владелец, стирается
 * только после подтверждённого Enforcing.
 * Hold протух: pid мёртв или переиспользован, pid не записан дольше 10 с или метке больше 300 с.
 */
final class EvoSelinuxHold {
    static final String DIR = "/dev/evodeck-hold";
    static final String DEFERRED = DIR + "/evo-enforce-deferred";
    /** Долги прошлых версий: до 1.103 реестр лежал в общедоступном /dev/evodeck. */
    static final String DEFERRED_OLD = "/dev/evodeck/evo-enforce-deferred";
    static final String OWED_OLD = "/dev/evodeck/evo-enforce-owed";
    static final String LEGACY_HOLD = "/data/local/tmp/evodeck/run/selinux-install.hold";
    static final String LEGACY_DEFERRED = "/data/local/tmp/evodeck/run/selinux-install.deferred";
    static final String ENFORCE = "/sys/fs/selinux/enforce";
    static final long MAX_AGE_S = 300L;
    static final long NO_PID_GRACE_MS = 10_000L;

    /** Итог [release]. */
    static final int NOTHING = 0;
    static final int DEFERRED_TO_OTHER = 1;
    static final int RESTORED = 2;
    /** Enforcing не подтвердился: долг оставлен на диске следующему владельцу. */
    static final int FAILED = 3;

    private final File lock;
    private final int pid;
    private boolean held;
    private boolean owed;

    private EvoSelinuxHold(File lock, int pid, boolean held) {
        this.lock = lock;
        this.pid = pid;
        this.held = held;
    }

    /** Зарегистрировать hold (atomic mkdir). Неудача — объект всё равно годен для release. */
    static EvoSelinuxHold acquire(String tag) {
        int pid = android.os.Process.myPid();
        File dir = new File(DIR);
        dir.mkdirs();
        // Пишет только root: иначе чужой процесс подложил бы «живой» hold и затянул permissive.
        dir.setReadable(true, false);
        dir.setExecutable(true, false);
        dir.setWritable(false, false);
        dir.setWritable(true, true);
        File lock = new File(dir, "evo-inject-se-" + tag + "-" + pid + ".lock");
        // Имя уникально по pid: остаться мог только hold мёртвого процесса с тем же pid.
        deleteTree(lock);
        boolean ok = false;
        if (lock.mkdir()) {
            // meta раньше pid: кто видит pid, видит и meta.
            writeText(new File(lock, "meta"), dash(uptime()) + " " + dash(startTime(pid)));
            ok = writeText(new File(lock, "pid"), String.valueOf(pid));
        }
        return new EvoSelinuxHold(lock, pid, ok);
    }

    /** Мы снимаем Enforcing: вызвать до setenforce 0 (умрём — долг перейдёт выжившим). */
    void markOwed() {
        owed = true;
        if (held) writeText(new File(lock, "owed"), "");
    }

    /**
     * Снять hold и вернуть Enforcing, если его должны (сами сняли, долг deferred или
     * протухший владелец с owed) и живых чужих hold нет. Иначе долг — в deferred.
     * Повторный вызов безвреден (работает как «подмести долг»).
     */
    int release(Runnable setEnforcing) {
        boolean owe = owed || debt();
        owed = false;
        // Долг до снятия своего hold: закрывает гонку двух последних владельцев.
        if (owe) writeText(new File(DEFERRED), "");
        if (held) {
            held = false;
            deleteTree(lock);
        }
        boolean live = false;
        boolean legacyLive = false;
        File[] all = new File(DIR).listFiles();
        if (all != null) {
            for (File l : all) {
                String n = l.getName();
                if (!n.startsWith("evo-inject-") || !n.endsWith(".lock") || !l.isDirectory()) continue;
                if (new File(l, "done").exists()) continue;
                if (isLive(l)) {
                    live = true;
                    continue;
                }
                File o = new File(l, "owed");
                if (o.exists()) {
                    owe = true;
                    writeText(new File(DEFERRED), "");
                    o.delete();
                }
                if (n.startsWith("evo-inject-se-")) deleteTree(l);
            }
        }
        File legacy = new File(LEGACY_HOLD);
        if (legacy.isFile() && !String.valueOf(pid).equals(readText(legacy).trim())
                && isLegacyLive(legacy)) {
            live = true;
            legacyLive = true;
        }
        // Другой владелец мог закрыться между первой проверкой и снятием нашего hold.
        if (debt()) owe = true;
        if (!owe) return NOTHING;
        if (live) {
            // Старый EvoInstall смотрит только свой deferred.
            if (legacyLive) writeText(new File(LEGACY_DEFERRED), "");
            return DEFERRED_TO_OTHER;
        }
        for (int i = 0; i < 2; i++) {
            if (i > 0) pause(300);
            setEnforcing.run();
            if ("1".equals(readText(new File(ENFORCE)).trim())) {
                // Долг стираем только по факту.
                new File(DEFERRED).delete();
                new File(DEFERRED_OLD).delete();
                new File(OWED_OLD).delete();
                return RESTORED;
            }
        }
        writeText(new File(DEFERRED), "");
        return FAILED;
    }

    /** Hold без своего каталога: только долг протухших/отложенных (старт процесса). */
    static int sweep(Runnable setEnforcing) {
        return new EvoSelinuxHold(new File(DIR, ".none"), android.os.Process.myPid(), false)
                .release(setEnforcing);
    }

    private static boolean debt() {
        return new File(DEFERRED).exists() || new File(DEFERRED_OLD).exists() || new File(OWED_OLD).exists();
    }

    private static boolean isLive(File holder) {
        File pidFile = new File(holder, "pid");
        String p = readText(pidFile).trim();
        if (p.isEmpty()) {
            // mkdir уже сделан, pid пишется: ждём чуть-чуть, а не верим часам.
            pause(300);
            p = readText(pidFile).trim();
        }
        if (!p.matches("[0-9]+")) {
            long m = holder.lastModified();
            long age = m > 0 ? System.currentTimeMillis() - m : -1;
            return age >= 0 && age <= NO_PID_GRACE_MS;
        }
        if (!new File("/proc/" + p).isDirectory()) return false;
        String[] meta = readText(new File(holder, "meta")).trim().split("\\s+");
        long since = num(meta[0]);
        long start = meta.length > 1 ? num(meta[1]) : -1;
        long now = startTime(num(p));
        if (start >= 0 && now >= 0 && start != now) return false;
        long up = uptime();
        return since < 0 || up < 0 || up - since <= MAX_AGE_S;
    }

    /**
     * pid-файл старого EvoInstall: аптайма в нём нет, возраст — по mtime. Каталог run открыт на
     * запись всем, поэтому файл не от root не признаём.
     */
    private static boolean isLegacyLive(File f) {
        try {
            if (Os.stat(f.getPath()).st_uid != 0) return false;
        } catch (Throwable ignored) {
        }
        String p = readText(f).trim();
        if (!p.matches("[0-9]+") || !new File("/proc/" + p).isDirectory()) return false;
        long m = f.lastModified();
        return m <= 0 || System.currentTimeMillis() - m <= MAX_AGE_S * 1000L;
    }

    /** Аптайм, целые секунды; -1 — не прочитан. */
    private static long uptime() {
        String s = readText(new File("/proc/uptime")).trim();
        int dot = s.indexOf('.');
        return num(dot > 0 ? s.substring(0, dot) : s);
    }

    /** starttime (поле 22 /proc/pid/stat, считаем после последней скобки имени); -1 — не прочитан. */
    private static long startTime(long pid) {
        String s = readText(new File("/proc/" + pid + "/stat"));
        int i = s.lastIndexOf(") ");
        if (i < 0) return -1;
        String[] f = s.substring(i + 2).trim().split("\\s+");
        return f.length > 19 ? num(f[19]) : -1;
    }

    private static long num(String s) {
        return s.matches("[0-9]{1,18}") ? Long.parseLong(s) : -1;
    }

    private static String dash(long v) {
        return v < 0 ? "-" : String.valueOf(v);
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static boolean writeText(File f, String s) {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.US_ASCII));
            f.setReadable(true, false);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String readText(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1024];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.US_ASCII) : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) k.delete();
        f.delete();
    }
}
