import android.app.PendingIntent;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;

/**
 * Install an APK through PackageInstaller API instead of the vendor-blocked
 * `pm install` shell command.
 *
 * Run as root:
 *   CLASSPATH=/data/local/tmp/evo.dex app_process /system/bin EvoInstallSimple /data/local/tmp/app.apk
 */
public final class EvoInstallSimple {

    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("EVOINSTALL_USAGE <apk> [package]");
            System.exit(2);
        }
        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            try {
                Class.forName("android.app.ActivityThread")
                        .getMethod("systemMain").invoke(null);
            } catch (Throwable ignore) {
            }
            Context ctx = systemContext();
            if (ctx == null) throw new IllegalStateException("no system context");

            File apk = new File(args[0]);
            if (!apk.isFile()) throw new IllegalStateException("apk missing: " + apk);

            PackageManager pm = ctx.getPackageManager();
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (archive == null) throw new IllegalStateException("cannot read apk");
            String pkg = args.length > 1 ? args[1] : archive.packageName;
            if (pkg == null || pkg.isEmpty()) throw new IllegalStateException("no package name");

            long oldVersion = -1L;
            long oldUpdateTime = -1L;
            try {
                PackageInfo old = pm.getPackageInfo(pkg, 0);
                oldVersion = versionCode(old);
                oldUpdateTime = old.lastUpdateTime;
            } catch (PackageManager.NameNotFoundException notInstalled) {
                oldVersion = -1L;
                oldUpdateTime = -1L;
            }
            System.out.println("EVOINSTALL_START " + pkg + " old=" + oldVersion);

            PackageInstaller installer = pm.getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(pkg);
            params.setSize(apk.length());
            // PackageInstaller normally replaces an existing package, but this
            // vendor build requires INSTALL_REPLACE_EXISTING explicitly.
            // SessionParams.setInstallFlags() is @hide; set it via reflection.
            try {
                java.lang.reflect.Method m = params.getClass()
                        .getMethod("setInstallFlags", int.class);
                m.setAccessible(true);
                m.invoke(params, 0x00000002);
                System.out.println("EVOINSTALL_FLAGS replace=method");
            } catch (Throwable t1) {
                try {
                    java.lang.reflect.Field f = params.getClass()
                            .getDeclaredField("installFlags");
                    f.setAccessible(true);
                    f.setInt(params, 0x00000002);
                    System.out.println("EVOINSTALL_FLAGS replace=field");
                } catch (Throwable t2) {
                    System.out.println("EVOINSTALL_FLAGS replace=missing " + t2);
                }
            }
            int sessionId = installer.createSession(params);
            PackageInstaller.Session session = installer.openSession(sessionId);
            try (FileInputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                session.fsync(out);
            }
            // Явный PendingIntent в app-процесс EvoDeck (см. InstallResultReceiver):
            // system_server не может вызвать binder в su-домен (avc denied).
            Intent result = new Intent();
            result.setClassName("com.evolute.evodeck",
                    "com.evolute.evodeck.api.InstallResultReceiver");
            result.putExtra("evo_session", sessionId);
            result.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (android.os.Build.VERSION.SDK_INT >= 31) piFlags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pending = PendingIntent.getBroadcast(ctx, sessionId, result, piFlags);
            session.commit(pending.getIntentSender());
            session.close();

            int gonePolls = 0;
            for (int i = 0; i < 60; i++) {
                boolean installed = false;
                PackageInfo info = null;
                try {
                    info = pm.getPackageInfo(pkg, 0);
                    // Fresh install: NameNotFound means "not yet installed", never success.
                    // Reinstall with the same versionCode: lastUpdateTime must change too.
                    if (oldVersion < 0) {
                        installed = true;
                    } else {
                        installed = versionCode(info) != oldVersion
                                || info.lastUpdateTime != oldUpdateTime;
                    }
                } catch (PackageManager.NameNotFoundException notYet) {
                    installed = false;
                }
                if (installed && info != null) {
                    System.out.println("EVOINSTALL_OK " + pkg + " versionCode="
                            + versionCode(info));
                    System.exit(0);
                }
                if (i == 0 || i == 5 || i == 15 || i == 30) {
                    try {
                        PackageInstaller.SessionInfo si = installer.getSessionInfo(sessionId);
                        System.out.println("EVOINSTALL_SESSION t=" + i
                                + " " + (si == null ? "gone"
                                : ("active=" + si.isActive() + " progress=" + si.getProgress())));
                    } catch (Throwable t) {
                        System.out.println("EVOINSTALL_SESSION t=" + i + " err=" + t);
                    }
                }
                // Session gone without a package change: installation failed/cancelled.
                // Allow a short grace period in case PackageManager info lags behind.
                try {
                    PackageInstaller.SessionInfo si = installer.getSessionInfo(sessionId);
                    if (si == null) {
                        gonePolls++;
                        if (gonePolls >= 3) {
                            System.out.println("EVOINSTALL_FAIL session gone without install");
                            System.exit(2);
                        }
                    } else {
                        gonePolls = 0;
                    }
                } catch (Throwable ignored) {
                }
                Thread.sleep(1000);
            }
            System.out.println("EVOINSTALL_PENDING " + pkg + " old=" + oldVersion);
            System.exit(3);
        } catch (Throwable t) {
            Throwable r = t;
            while (r.getCause() != null) r = r.getCause();
            System.out.println("EVOINSTALL_FAIL " + r.getClass().getSimpleName() + ": " + r.getMessage());
            System.exit(2);
        }
    }

    /** getLongVersionCode() is API 28; d8 targets min-api 26. */
    private static long versionCode(PackageInfo info) {
        if (android.os.Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
        return info.versionCode;
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object inst = at.getMethod("currentActivityThread").invoke(null);
            if (inst == null) inst = at.getMethod("systemMain").invoke(null);
            Context sys = (Context) at.getMethod("getSystemContext").invoke(inst);
            for (String p : new String[]{"com.evolute.evodeck", "com.seres.publicadapter", "com.seres.settings"}) {
                try {
                    Context c = sys.createPackageContext(p, 0);
                    if (c != null) return fixedContext(c, p);
                } catch (Throwable ignore) {
                }
            }
            return fixedContext(sys, "com.evolute.evodeck");
        } catch (Throwable t) {
            return null;
        }
    }

    private static Context fixedContext(final Context base, final String pkg) {
        final ApplicationInfo info;
        ApplicationInfo tmp;
        try {
            tmp = new ApplicationInfo(base.getApplicationInfo());
        } catch (Throwable t) {
            tmp = new ApplicationInfo();
        }
        tmp.packageName = pkg;
        info = tmp;
        return new ContextWrapper(base) {
            @Override public String getPackageName() { return pkg; }
            @Override public String getOpPackageName() { return pkg; }
            @Override public ApplicationInfo getApplicationInfo() { return info; }
            @Override public Context getApplicationContext() { return this; }
        };
    }
}

