import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;

/**
 * EvoDeck privileged installer helper. Runs as a short-lived app_process and
 * uses the public PackageInstaller API first, then "cmd package install" as a
 * mechanics fallback. SELinux is switched to Permissive only for the PackageInstaller
 * session (restored right after commit / in finally, coordinated with EvoDeck windows
 * via a hold file in /data/local/tmp/evodeck/run). It never injects code into
 * another process.
 *
 * Usage:
 *   EvoInstall probe <result.json>
 *   EvoInstall install <apk> <result.json> <pkg> <versionCode> <sha256> [allowDowngrade]
 */
public final class EvoInstall {

    private static final int F_REPLACE = 0x00000002;
    private static final int F_ALLOW_TEST = 0x00000004;
    private static final int F_REQUEST_DOWNGRADE = 0x00000080;
    private static final long MAX_APK = 300L * 1024 * 1024;

    public static void main(String[] argv) {
        int rc = 50;
        JSONObject result = new JSONObject();
        try {
            try {
                Looper.prepareMainLooper();
            } catch (Throwable ignored) {
            }
            if (argv.length >= 2 && "probe".equals(argv[0])) {
                result = probe(argv[1]);
                rc = result.optBoolean("ok", false) ? 0 : 12;
            } else if (argv.length >= 6 && "install".equals(argv[0])) {
                result = install(argv[1], argv[2], argv[3],
                        Long.parseLong(argv[4]), argv[5],
                        argv.length > 6 && "1".equals(argv[6]));
                rc = result.optBoolean("ok", false) ? 0 : result.optInt("exit", 20);
            } else {
                result.put("ok", false).put("code", "ARGS")
                        .put("message", "usage: EvoInstall probe|install ...");
            }
        } catch (Throwable t) {
            try {
                result.put("ok", false).put("code", "INTERNAL")
                        .put("stage", result.optString("stage", "start"))
                        .put("message", root(t));
            } catch (Throwable ignored) {
            }
        }
        String resultPath = argv.length >= 2 && "probe".equals(argv[0])
                ? argv[1] : (argv.length >= 3 ? argv[2] : null);
        writeResult(resultPath, result);
        System.out.println("EVOINST_DONE " + result);
        System.out.flush();
        Runtime.getRuntime().halt(rc);
    }

    private static JSONObject probe(String resultPath) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true).put("uid", Process.myUid()).put("pid", Process.myPid());
        o.put("sdk", android.os.Build.VERSION.SDK_INT);
        o.put("packageInstaller", true);
        try {
            Context c = systemContext();
            o.put("context", c != null);
            o.put("packageInstaller", c != null && c.getPackageManager().getPackageInstaller() != null);
        } catch (Throwable t) {
            o.put("context", false).put("contextError", root(t));
        }
        boolean intentSenderCtor = false;
        try {
            Constructor<IntentSender> c = IntentSender.class.getDeclaredConstructor(IBinder.class);
            c.setAccessible(true);
            intentSenderCtor = true;
        } catch (Throwable ignored) {
        }
        o.put("intentSenderCtor", intentSenderCtor);
        boolean installFlags = false;
        try {
            Field f = PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
            installFlags = true;
        } catch (Throwable ignored) {
        }
        o.put("installFlags", installFlags);
        o.put("selinux", readFile("/proc/self/attr/current"));
        o.put("enforce", readFile("/sys/fs/selinux/enforce"));
        writeResult(resultPath, o);
        return o;
    }

    private static JSONObject install(String apkPath, String resultPath, String pkg,
                                      long versionCode, String sha256, boolean allowDowngrade) {
        JSONObject o = new JSONObject();
        File apk = new File(apkPath);
        try {
            o.put("stage", "preflight");
            if (!apk.isFile()) throw new IOException("APK not found");
            if (apk.length() <= 0 || apk.length() > MAX_APK) throw new IOException("APK size invalid");
            if (!sha256.isEmpty() && !sha256.equalsIgnoreCase(sha256(apk))) {
                throw new IOException("sha256 mismatch");
            }
            if (pkg == null || pkg.isEmpty() || versionCode <= 0) {
                Context c = systemContext();
                android.content.pm.PackageInfo ai = c.getPackageManager()
                        .getPackageArchiveInfo(apk.getAbsolutePath(),
                                PackageManager.GET_SIGNING_CERTIFICATES);
                if (ai == null) throw new IOException("cannot inspect APK");
                pkg = ai.packageName;
                versionCode = versionCode(ai);
            }
            o.put("pkg", pkg).put("versionCode", versionCode).put("size", apk.length());
            markReached(resultPath);

            JSONObject pi;
            try {
                pi = installWithPackageInstaller(apk, pkg, versionCode, allowDowngrade, o);
            } catch (MechanicsException me) {
                o.put("pi_error", me.getMessage());
                o.put("pi_stage", o.optString("stage", ""));
                o.put("pi_trace", o.optString("pi_trace", ""));
                pi = installWithCmd(apk, o);
            }
            if (pi.optBoolean("ok", false)) {
                pi.put("stage", "verify");
                verify(pkg, versionCode, pi);
            }
            pi.put("sha256", sha256(apk));
            return pi;
        } catch (Throwable t) {
            try {
                o.put("ok", false).put("code", classify(root(t)))
                        .put("message", root(t)).put("exit", 20);
            } catch (Throwable ignored) {
            }
            return o;
        }
    }

    /**
     * Метка «дальше — PackageInstaller»: evod-<id>.pi рядом с результатом. По ней EvodJob отличает падение при запуске от
     * падения посреди установки. Не записалась — не ставим: иначе EvoDeck мог бы открыть вторую сессию параллельно.
     */
    private static void markReached(String resultPath) throws IOException {
        if (resultPath == null || !resultPath.endsWith(".json")) return;
        String mark = resultPath.substring(0, resultPath.length() - 5) + ".pi";
        try (FileOutputStream out = new FileOutputStream(mark)) {
            out.write('1');
            out.getFD().sync();
        }
    }

    private static JSONObject installWithPackageInstaller(File apk, String pkg,
                                                          long versionCode, boolean allowDowngrade,
                                                          JSONObject o) throws Exception {
        boolean restoreEnforce = selinuxEnforcing();
        boolean restored = false;
        // Hold в общем реестре SELinux (EvoSelinuxHold): пока он жив, окна EvoDeck, скрипты
        // и демон климата не возвращают Enforcing посреди работы с PackageInstaller.
        takeHold(restoreEnforce);
        // Реестр недоступен — прежнее поведение: Enforcing возвращаем сами.
        final boolean shared = hold != null;
        try {
            o.put("stage", "create");
            Context ctx = systemContext();
            if (ctx == null) throw new MechanicsException("no system context");
            // На этой прошивке в Enforcing binder-вызовы PackageInstaller из
            // su-домена возвращают DeadSystemException. Открываем SELinux только
            // на время работы с PackageInstaller и возвращаем как было сразу
            // после commit (и в finally при ошибке).
            if (restoreEnforce) setSelinuxEnforcing(false);
            PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            try {
                Method m = sp.getClass().getMethod("setAppPackageName", String.class);
                m.invoke(sp, pkg);
            } catch (Throwable ignored) {
            }
            sp.setSize(apk.length());
            int flags = F_REPLACE;
            if (allowDowngrade) flags |= F_REQUEST_DOWNGRADE;
            setInstallFlags(sp, flags);

            int id = pi.createSession(sp);
            o.put("session", id).put("stage", "write");
            PackageInstaller.Session session = pi.openSession(id);
            boolean committed = false;
            try {
                long written;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (FileInputStream in = new FileInputStream(apk);
                     java.io.OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    written = 0;
                    while ((n = in.read(buf)) >= 0) {
                        out.write(buf, 0, n);
                        md.update(buf, 0, n);
                        written += n;
                    }
                    out.flush();
                    session.fsync(out);
                }
                String actual = hex(md.digest());
                o.put("written", written).put("writtenSha256", actual);
                if (written != apk.length()) throw new IOException("short write");

                // PackageInstaller доставляет результат обычному app-процессу EvoDeck
                // через явный PendingIntent; binder из su-домена
                // system_server вызывать не может.
                String resultPath = "/data/data/com.evolute.evodeck/files/install-result-" + id + ".json";
                File resultFile = new File(resultPath);
                resultFile.delete();
                new File(resultPath + ".tmp").delete();
                Intent resultIntent = new Intent();
                resultIntent.setClassName("com.evolute.evodeck",
                        "com.evolute.evodeck.api.InstallResultReceiver");
                resultIntent.putExtra("evo_session", id);
                String nonce = Long.toHexString(new java.security.SecureRandom().nextLong());
                resultIntent.putExtra("evo_nonce", nonce);
                resultIntent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES
                        | Intent.FLAG_RECEIVER_FOREGROUND);
                long oldUpdate = -1;
                try {
                    oldUpdate = ctx.getPackageManager().getPackageInfo(pkg, 0).lastUpdateTime;
                } catch (Throwable ignored) {
                }
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    piFlags |= PendingIntent.FLAG_MUTABLE;
                }
                PendingIntent pending = PendingIntent.getBroadcast(ctx, id, resultIntent, piFlags);

                o.put("stage", "commit");
                session.commit(pending.getIntentSender());
                committed = true;
                if (restoreEnforce && !shared) setSelinuxEnforcing(true);
                // Общий реестр вернёт Enforcing, если чужих живых hold нет (иначе — последний).
                releaseHold();
                restored = true;
                o.put("selinux_restored", getenforce());
                o.put("stage", "await");
                JSONObject status = awaitResult(resultFile, nonce, 120);
                resultFile.delete();
                if (status == null) {
                    try {
                        android.content.pm.PackageInfo now =
                                ctx.getPackageManager().getPackageInfo(pkg, 0);
                        if (versionCode(now) == versionCode && now.lastUpdateTime != oldUpdate) {
                            o.put("status", PackageInstaller.STATUS_SUCCESS)
                                    .put("statusName", "NO_RESULT_VERIFIED")
                                    .put("ok", true).put("engine", "pi");
                            return o;
                        }
                    } catch (Throwable ignored) {
                    }
                    o.put("ok", false).put("code", "TIMEOUT")
                            .put("message", "no install result from PackageInstaller")
                            .put("exit", 31);
                    return o;
                }
                o.put("status", status.optInt("status", -1));
                o.put("statusName", status.optString("name", ""));
                o.put("message", status.optString("message", ""));
                o.put("legacy", status.optInt("legacy", 0));
                if (status.optInt("status", -1) != PackageInstaller.STATUS_SUCCESS) {
                    o.put("ok", false).put("code", classify(status.optString("message", "")))
                            .put("exit", 30);
                    return o;
                }
                o.put("ok", true).put("engine", "pi");
                return o;
            } catch (Throwable t) {
                if (!committed) {
                    try {
                        session.abandon();
                    } catch (Throwable ignored) {
                    }
                }
                throw t;
            } finally {
                try {
                    session.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (MechanicsException me) {
            throw me;
        } catch (Throwable t) {
            StringBuilder sb = new StringBuilder();
            for (StackTraceElement e : t.getStackTrace()) sb.append(e.toString()).append(" | ");
            o.put("pi_trace", t.getClass().getName() + ": " + t.getMessage() + " @ " + sb);
            throw new MechanicsException(root(t));
        } finally {
            if (restoreEnforce && !restored && !shared) setSelinuxEnforcing(true);
            releaseHold();
        }
    }

    private static final String RUN_DIR = "/data/local/tmp/evodeck/run";
    private static final String HOLD_FILE = RUN_DIR + "/selinux-install.hold";
    private static final String DEFERRED_FILE = RUN_DIR + "/selinux-install.deferred";
    private static boolean holding = false;
    /** Общий реестр SELinux-hold (EvoSelinuxHold, docs/SELINUX-HOLD.md). */
    private static EvoSelinuxHold hold;

    private static final Runnable ENFORCE = new Runnable() {
        @Override
        public void run() {
            setSelinuxEnforcing(true);
        }
    };

    /**
     * Взять hold в общем реестре (+ старый pid-файл HOLD_FILE для SelinuxWindow до 1.102).
     * [owed] — мы сейчас снимем Enforcing: умрём — долг перейдёт выжившим владельцам.
     */
    private static void takeHold(boolean owed) {
        try {
            hold = EvoSelinuxHold.acquire("evoinstall");
            if (owed) hold.markOwed();
        } catch (Throwable ignored) {
        }
        try {
            new File(RUN_DIR).mkdirs();
            // Старый долг не теряем: переносим на свой hold, release его погасит.
            File old = new File(DEFERRED_FILE);
            if (old.exists() && hold != null) {
                hold.markOwed();
                old.delete();
            }
            try (FileOutputStream out = new FileOutputStream(HOLD_FILE)) {
                out.write(String.valueOf(Process.myPid()).getBytes("US-ASCII"));
            }
            holding = true;
        } catch (Throwable ignored) {
        }
    }

    /**
     * Снять hold. Enforcing возвращает общий реестр: только если его должны (сняли мы, долг
     * evo-enforce-deferred или старый selinux-install.deferred от SelinuxWindow до 1.102)
     * и нет живого чужого hold — тогда долг остаётся последнему владельцу. Вторая проверка
     * старой метки через паузу закрывает гонку старого окна «прочитал hold, метку записал после».
     */
    private static void releaseHold() {
        EvoSelinuxHold h = hold;
        boolean legacy = holding;
        if (h == null && !legacy) return;
        hold = null;
        holding = false;
        if (legacy) new File(HOLD_FILE).delete();
        for (int i = 0; i < 2; i++) {
            File d = new File(DEFERRED_FILE);
            boolean legacyOwed = legacy && d.exists();
            if (legacyOwed) d.delete();
            if (h != null) {
                if (legacyOwed) h.markOwed();
                if (i == 0 || legacyOwed) h.release(ENFORCE);
            } else if (legacyOwed) {
                setSelinuxEnforcing(true);
            }
            if (!legacy) return;
            if (i == 0) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    /** Ждём JSON от InstallResultReceiver; PENDING_USER_ACTION (-1) — ещё не финал. */
    private static JSONObject awaitResult(File file, String nonce, int seconds)
            throws InterruptedException {
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            if (file.isFile() && file.length() > 0) {
                try {
                    JSONObject j = new JSONObject(readText(file));
                    int st = j.optInt("status", -2);
                    if (st != -2 && st != PackageInstaller.STATUS_PENDING_USER_ACTION
                            && nonce.equals(j.optString("nonce", ""))) {
                        return j;
                    }
                } catch (Throwable ignored) {
                }
            }
            Thread.sleep(200);
        }
        return null;
    }

    private static String readText(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 65536L)];
            int off = 0;
            int n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            return new String(buf, 0, off, "UTF-8");
        }
    }

    private static JSONObject installWithCmd(File apk, JSONObject o) throws Exception {
        o.put("stage", "cmd");
        ProcessBuilder pb = new ProcessBuilder("/system/bin/cmd", "package", "install", "-r", apk.getAbsolutePath());
        pb.redirectErrorStream(true);
        final java.lang.Process p = pb.start();
        // Вывод читаем в отдельном потоке: чтение до EOF в этом потоке висело бы вечно,
        // если `cmd package install` завис (waitFor с таймаутом тогда не наступал).
        final java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] b = new byte[4096];
                int n;
                try (java.io.InputStream in = p.getInputStream()) {
                    while ((n = in.read(b)) >= 0) {
                        synchronized (buf) {
                            if (buf.size() < 64 * 1024) buf.write(b, 0, n);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "evoinstall-cmd-out");
        reader.setDaemon(true);
        reader.start();
        boolean done = p.waitFor(120, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            p.waitFor(5, TimeUnit.SECONDS);
        }
        reader.join(5000);
        String out;
        synchronized (buf) {
            out = new String(buf.toByteArray(), "UTF-8");
        }
        if (!done) out = out + "\n[timeout 120 s, cmd killed]";
        o.put("cmdOutput", out.length() > 2000 ? out.substring(0, 2000) : out);
        boolean ok = done && p.exitValue() == 0 && out.contains("Success");
        o.put("ok", ok).put("engine", "cmd");
        if (!ok) o.put("code", classify(out)).put("exit", 30);
        return o;
    }

    private static void verify(String pkg, long versionCode, JSONObject o) throws Exception {
        Context ctx = systemContext();
        if (ctx == null) throw new IOException("no system context");
        PackageManager pm = ctx.getPackageManager();
        android.content.pm.PackageInfo info = pm.getPackageInfo(pkg, 0);
        long actual = versionCode(info);
        o.put("installedVersionCode", actual);
        o.put("installedVersionName", info.versionName);
        o.put("lastUpdateTime", info.lastUpdateTime);
        if (actual != versionCode) {
            o.put("ok", false).put("code", "INCONSISTENT")
                    .put("message", "installed versionCode " + actual + " != " + versionCode)
                    .put("exit", 40);
        }
    }

    private static boolean selinuxEnforcing() {
        return "1".equals(getenforce());
    }

    private static String getenforce() {
        return readFile("/sys/fs/selinux/enforce").trim();
    }

    private static void setSelinuxEnforcing(boolean enforce) {
        try (FileOutputStream out = new FileOutputStream("/sys/fs/selinux/enforce")) {
            out.write((enforce ? "1" : "0").getBytes("US-ASCII"));
            out.flush();
            out.getFD().sync();
        } catch (Throwable ignored) {
        }
    }

    private static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        return (Context) at.getMethod("getSystemContext").invoke(thread);
    }

    private static void setInstallFlags(PackageInstaller.SessionParams sp, int flags) throws Exception {
        Field f = PackageInstaller.SessionParams.class.getDeclaredField("installFlags");
        f.setAccessible(true);
        f.setInt(sp, f.getInt(sp) | flags);
    }

    private static String classify(String message) {
        String m = message == null ? "" : message.toLowerCase();
        if (m.contains("adb") && m.contains("disabled")) return "ROM_BLOCKED";
        if (m.contains("blocked")) return "ROM_BLOCKED";
        if (m.contains("downgrade")) return "DOWNGRADE";
        if (m.contains("signature") || m.contains("incompatible")) return "SIGNATURE";
        if (m.contains("storage")) return "STORAGE";
        if (m.contains("invalid")) return "INVALID";
        return "FAILED";
    }

    private static final class MechanicsException extends Exception {
        MechanicsException(String message) {
            super(message);
        }
    }

    private static void writeResult(String path, JSONObject o) {
        if (path == null || path.isEmpty()) return;
        try {
            File f = new File(path);
            File tmp = new File(path + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString().getBytes("UTF-8"));
                out.flush();
                out.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable ignored) {
        }
    }

    private static long versionCode(android.content.pm.PackageInfo info) {
        // PackageInfo has no "longVersionCode" field: the old reflection always fell back to
        // the int versionCode and dropped versionCodeMajor.
        if (android.os.Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
        return info.versionCode;
    }

    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private static String readFile(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            byte[] b = new byte[256];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String root(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null) c = c.getCause();
        String m = c.getMessage();
        return c.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }
}
