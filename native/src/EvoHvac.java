import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * Direct client for the HVAC app's platform-adapter service.
 *
 * Why: SeresPlatformAdapter in a cold app_process does not connect to the vendor
 * adapter (support=false, all reads return 0). The HVAC app itself exposes
 * com.seres.hvac/.service.VoiceControlService implementing
 * com.seres.adapter.ISeresPlatformAdapter, so we bind to it directly and call
 * setValue/getValueSync through reflection (no compile-time AIDL dependency).
 *
 * Usage: EvoHvac get <KEY> | set <KEY> <VALUE>
 * Output: EVOHVAC_GET <KEY>=<value> | EVOHVAC_SET <KEY>=<value> actual=<value>
 * Keep this file ASCII-only (build-native javac may default to cp1251).
 */
public final class EvoHvac {

    private static final String PKG = "com.seres.hvac";
    private static final String SVC = "com.seres.hvac.service.VoiceControlService";

    private static volatile Object svc = null;
    private static final Object lock = new Object();
    private static volatile String out = null;

    public static void main(final String[] a) {
        try {
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            // Register this process with ActivityManager, otherwise bindService from a
            // bare app_process fails with "Unable to find app for caller IApplicationThread".
            try { Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null); }
            catch (Throwable ignore) {}
            final Looper main = Looper.getMainLooper();
            final Context ctx = systemContext();
            if (ctx == null) { System.out.println("EVOHVAC_FAIL no-context"); System.exit(2); }

            final ServiceConnection conn = new ServiceConnection() {
                public void onServiceConnected(ComponentName n, IBinder b) {
                    try {
                        Class<?> stub = Class.forName("com.seres.adapter.ISeresPlatformAdapter$Stub");
                        svc = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
                    } catch (Throwable t) { svc = null; }
                    synchronized (lock) { lock.notifyAll(); }
                }
                public void onServiceDisconnected(ComponentName n) { svc = null; }
            };

            final Intent i = new Intent();
            i.setComponent(new ComponentName(PKG, SVC));
            final boolean bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);

            final String[] args = a;
            Thread worker = new Thread(new Runnable() {
                public void run() {
                    try {
                        synchronized (lock) {
                            long end = System.currentTimeMillis() + 6000;
                            while (svc == null && System.currentTimeMillis() < end) lock.wait(200);
                        }
                        if (svc == null) {
                            out = "EVOHVAC_FAIL bind=" + bound + " no-service";
                        } else {
                            out = op(svc, args);
                        }
                    } catch (Throwable t) {
                        out = "EVOHVAC_FAIL " + t.getClass().getSimpleName() + ":" + t.getMessage();
                    } finally {
                        new Handler(main).post(new Runnable() {
                            public void run() { try { main.quit(); } catch (Throwable ignore) {} }
                        });
                    }
                }
            });
            worker.setDaemon(true);
            worker.start();
            Looper.loop();

            try { ctx.unbindService(conn); } catch (Throwable ignore) {}
            System.out.println(out == null ? "EVOHVAC_FAIL empty" : out);
            System.exit(0);
        } catch (Throwable t) {
            System.out.println("EVOHVAC_FAIL " + t.getClass().getSimpleName() + ":" + t.getMessage());
            System.exit(2);
        }
    }

    private static String op(Object s, String[] a) throws Exception {
        Class<?> c = s.getClass();
        if (a.length >= 2 && "get".equals(a[0])) {
            Object v = c.getMethod("getValueSync", String.class).invoke(s, a[1]);
            return "EVOHVAC_GET " + a[1] + "=" + v;
        }
        if (a.length >= 3 && "set".equals(a[0])) {
            c.getMethod("setValue", String.class, String.class).invoke(s, a[1], a[2]);
            Thread.sleep(800);
            Object v = null;
            try { v = c.getMethod("getValueSync", String.class).invoke(s, a[1]); } catch (Throwable ignore) {}
            return "EVOHVAC_SET " + a[1] + "=" + a[2] + " actual=" + v;
        }
        return "EVOHVAC_USAGE get <KEY> | set <KEY> <VALUE>";
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object inst = at.getMethod("currentActivityThread").invoke(null);
            if (inst == null) inst = at.getMethod("systemMain").invoke(null);
            Context sys = (Context) at.getMethod("getSystemContext").invoke(inst);
            for (String pkg : new String[]{"com.evolute.evodeck", "com.seres.hvac", "com.seres.settings"}) {
                try {
                    Context c = sys.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY);
                    if (c != null) return c;
                } catch (Throwable ignore) {}
            }
            return sys;
        } catch (Throwable t) {
            return null;
        }
    }
}
