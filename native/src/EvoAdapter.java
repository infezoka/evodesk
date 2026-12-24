import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.LogPrinter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * EvoAdapter - read/write car settings via SeresPlatformAdapter
 * (binder client to vehicle-hal / com.seres.publicadapter), standalone app_process.
 *
 *   EvoAdapter set ID_SETTING_DRIVE_MODE 1   # 3=ECO, 2=Comfort, 1=Sport
 *   EvoAdapter set ID_VCH_POWER_MODE 4       # 1=EV only, 4=engine (fuel) priority
 *   EvoAdapter setmany ID_VCH_WIN_POSITION_FL=0 ID_VCH_WIN_POSITION_FR=0
 *   EvoAdapter get ID_SETTING_CHECK_DRIVE_MODE
 *
 * setValue/getValueSync go through AdapterManager.g(key). In a cold app_process
 * AdapterManager is EMPTY (adapters register when the service connects in the main
 * process) -> NPE. Sequence for a child process:
 *   getInstance() -> init(Context,false,Printer) -> childProcessConnectAdapter(true)
 *   -> pump the main Looper (connection is async) -> getValueSync/setValue.
 *
 * NOTE: keep this file ASCII-only - build-native javac may default to cp1251.
 */
public final class EvoAdapter {

    private static volatile String result = null;
    private static volatile Throwable error = null;
    private static volatile String stage = "start";

    public static void main(final String[] a) {
        try {
            startWatchdog(12000);
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            try { Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null); }
            catch (Throwable ignore) {}
            final Looper main = Looper.getMainLooper();

            final Class<?> c = Class.forName("com.seres.adapter.SeresPlatformAdapter");
            final Object inst = c.getMethod("getInstance").invoke(null);
            if (inst == null) throw new IllegalStateException("getInstance=null");
            initAdapter(c, inst, systemContext());

            // The vendor getValueSync() may wait for a callback delivered on the main
            // Looper: running op() on the main thread would deadlock (returns 0 after
            // its own timeout). Keep the main Looper pumping and run op() on a worker
            // HandlerThread; quit the main loop once op() is done.
            final HandlerThread ht = new HandlerThread("evoadapter-op");
            ht.start();
            new Handler(ht.getLooper()).postDelayed(new Runnable() {
                public void run() {
                    try { stage = "op"; String r = op(c, inst, a); if (r != null) result = r; }
                    catch (Throwable t) { error = t; }
                    finally {
                        ht.quitSafely();
                        try { main.quit(); } catch (Throwable ignore) {}
                    }
                }
            }, 5000);
            Looper.loop();

            if (error != null) throw error;
            emit(result);
            System.exit(0);
        } catch (Throwable t) {
            emit("EVOADAPTER_FAIL " + diag(t));
            System.exit(2);
        }
    }

    private static final Object OUT_LOCK = new Object();
    private static boolean printed = false;

    /** One result line only: main() and the watchdog race at the deadline. */
    private static boolean emit(String line) {
        synchronized (OUT_LOCK) {
            if (printed) return false;
            printed = true;
            System.out.println(line);
            System.out.flush();
            return true;
        }
    }

    /** Last-resort guard: print whatever we have and exit if the op never returns. */
    private static void startWatchdog(final int ms) {
        Thread wd = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(ms); } catch (InterruptedException ie) { return; }
                // main() already printed and is exiting: do not add a stale second line.
                if (emit(result != null ? result : "EVOADAPTER_TIMEOUT " + stage)) {
                    Runtime.getRuntime().halt(3);
                }
            }
        });
        wd.setDaemon(true);
        wd.start();
    }

    private static void initAdapter(Class<?> c, Object inst, Context ctx) throws Exception {
        stage = "init";
        // find init by iteration (exact type of the last Printer param is unknown);
        // prefer 3-arg (Context, boolean, Printer), else 5-arg.
        Method init = findMethod(c, "init", 3);
        if (init == null) init = findMethod(c, "init", 5);
        if (init == null) throw new NoSuchMethodException("init(Context,...) not found");
        init.setAccessible(true);
        init.invoke(inst, buildArgs(init.getParameterTypes(), ctx));
        stage = "init-done";
        // register adapters from the child process (otherwise AdapterManager is empty)
        try {
            Method conn = findMethod(c, "childProcessConnectAdapter", 1);
            if (conn != null) { conn.setAccessible(true); conn.invoke(inst, true); stage = "connect-done"; }
            else stage = "connect-absent";
        } catch (Throwable t) {
            stage = "connect-fail:" + t.getClass().getSimpleName() + ":" + rootMsg(t);
        }
    }

    private static Method findMethod(Class<?> c, String name, int argc) {
        Method best = null;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name)) continue;
            if (m.getParameterTypes().length != argc) continue;
            if (best == null) best = m;
        }
        return best;
    }

    /** Args by the method's real types: Context->ctx, boolean->false, Printer->real instance|null. */
    private static Object[] buildArgs(Class<?>[] ps, Context ctx) {
        Object[] args = new Object[ps.length];
        for (int i = 0; i < ps.length; i++) {
            Class<?> p = ps[i];
            if (p == Context.class || p.isInstance(ctx)) args[i] = ctx;
            else if (p == boolean.class || p == Boolean.class) args[i] = Boolean.FALSE;
            else if (p == int.class || p == Integer.class) args[i] = 0;
            else args[i] = makeInstance(p, ctx);     // e.g. com.seres.adapter.Logger$LogPrinter
        }
        return args;
    }

    /** Best-effort construction of an object of the exact param type (vendor Printer etc.). */
    private static Object makeInstance(Class<?> want, Context ctx) {
        // android.util.LogPrinter if it fits (Printer interface)
        try {
            LogPrinter lp = new LogPrinter(Log.INFO, "EvoDeck");
            if (want.isInstance(lp)) return lp;
        } catch (Throwable ignore) {}
        // try constructors of the exact type (static or inner nested)
        for (Constructor<?> ctor : want.getDeclaredConstructors()) {
            try {
                ctor.setAccessible(true);
                Class<?>[] cp = ctor.getParameterTypes();
                Object[] ca = new Object[cp.length];
                for (int i = 0; i < cp.length; i++) {
                    Class<?> t = cp[i];
                    if (t == int.class || t == Integer.class) ca[i] = Log.INFO;
                    else if (t == String.class) ca[i] = "EvoDeck";
                    else if (t == boolean.class || t == Boolean.class) ca[i] = Boolean.FALSE;
                    else if (t == Context.class || (ctx != null && t.isInstance(ctx))) ca[i] = ctx;
                    else ca[i] = null;   // enclosing instance of inner class, etc.
                }
                return ctor.newInstance(ca);
            } catch (Throwable ignore) {}
        }
        return null;
    }

    private static String rootMsg(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getMessage();
    }

    private static String op(Class<?> c, Object inst, String[] a) throws Exception {
        if (a.length >= 3 && "set".equals(a[0])) {
            String key = a[1];
            String val = a[2];
            // isSupport is diagnostic only: on a cold child process it may be
            // false before adapters connect, while setValue still works.
            Object support = support(c, inst, key);
            String sup = support == null ? "unknown" : String.valueOf(support);
            c.getMethod("setValue", String.class, String.class).invoke(inst, key, val);
            String verifyKey = "ID_SETTING_DRIVE_MODE".equals(key)
                    ? "ID_SETTING_CHECK_DRIVE_MODE" : key;
            // The vendor setter is asynchronous. Give the adapter time to apply,
            // then read the real value back (the original app waits ~600 ms too).
            result = "EVOADAPTER_SET " + key + "=" + val
                    + " support=" + sup
                    + " VERIFY key=" + verifyKey + " actual=unknown timeout";
            try { Thread.sleep(800); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            String actual = read(c, inst, verifyKey);
            String v = actual == null ? "unknown" : actual;
            String verdict = actual == null ? "unknown"
                    : (actual.equals(val) ? "ok" : "mismatch");
            return "EVOADAPTER_SET " + key + "=" + val
                    + " support=" + sup
                    + " VERIFY key=" + verifyKey + " actual=" + v
                    + " expected=" + val + " " + verdict;
        } else if (a.length >= 2 && "get".equals(a[0])) {
            result = "EVOADAPTER_GET " + a[1] + "=timeout";
            Object v = c.getMethod("getValueSync", String.class).invoke(inst, a[1]);
            return "EVOADAPTER_GET " + a[1] + "=" + v;
        } else if (a.length >= 2 && "setmany".equals(a[0])) {
            return setMany(c, inst, a);
        }
        return "EVOADAPTER_USAGE set <KEY> <VALUE> | get <KEY> | setmany K=V [K=V...]";
    }

    /**
     * Apply several SeresPlatformAdapter keys in one child process.
     * Each arg is "KEY=VALUE"; values may contain '='.
     * The vendor setter is async: write all, wait once, then read all back.
     */
    private static String setMany(Class<?> c, Object inst, String[] a) throws Exception {
        List<String> keys = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        StringBuilder head = new StringBuilder("EVOADAPTER_SETMANY");
        for (int i = 1; i < a.length; i++) {
            String pair = a[i];
            int eq = pair == null ? -1 : pair.indexOf('=');
            if (eq <= 0) {
                head.append(" BAD:").append(pair);
                continue;
            }
            String key = pair.substring(0, eq);
            String val = pair.substring(eq + 1);
            try {
                Object support = support(c, inst, key);
                c.getMethod("setValue", String.class, String.class).invoke(inst, key, val);
                keys.add(key);
                vals.add(val);
                head.append(' ').append(key).append("=req:").append(val)
                        .append(" support=").append(support == null ? "unknown" : support);
            } catch (Throwable t) {
                head.append(' ').append(key).append("=ERR:").append(rootMsg(t));
            }
        }
        if (keys.isEmpty()) return head.toString();
        // Like `set`: if readback outlives the watchdog, report the accepted writes as
        // unverified instead of a bare EVOADAPTER_TIMEOUT (the client keys on wrote=/fail=).
        result = head + " wrote=" + keys.size() + " ok=0 fail=" + keys.size() + " verify=timeout";
        try { Thread.sleep(900); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        StringBuilder out = new StringBuilder(head);
        int ok = 0;
        int fail = 0;
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            String want = vals.get(i);
            String actual = read(c, inst, key);
            boolean good = actual != null && actual.equals(want);
            if (good) ok++; else fail++;
            out.append(' ').append(key).append("=actual:").append(actual == null ? "unknown" : actual)
                    .append(good ? ":ok" : ":mismatch");
        }
        out.append(" wrote=").append(keys.size())
                .append(" ok=").append(ok)
                .append(" fail=").append(fail);
        return out.toString();
    }

    private static Object support(Class<?> c, Object inst, String key) {
        try { return c.getMethod("isSupport", String.class).invoke(inst, key); }
        catch (Throwable ignore) { return null; }
    }

    private static String read(Class<?> c, Object inst, String key) {
        try {
            Object v = c.getMethod("getValueSync", String.class).invoke(inst, key);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object inst = at.getMethod("currentActivityThread").invoke(null);
            if (inst == null) inst = at.getMethod("systemMain").invoke(null);
            Context sys = (Context) at.getMethod("getSystemContext").invoke(inst);
            // Vendor adapter parses the package name and calls getApplicationContext().
            // "android" has no dot (length=7 crash), system context returns null app context.
            for (String pkg : new String[]{"com.evolute.evodeck", "com.seres.publicadapter", "com.seres.settings"}) {
                try {
                    Context c = sys.createPackageContext(pkg, 0);
                    if (c != null) return fixedContext(c, pkg);
                } catch (Throwable ignore) {}
            }
            // Last resort: keep the system context but present a dotted package name
            // and a non-null application context. Init only needs these two.
            return fixedContext(sys, "com.evolute.evodeck");
        } catch (Throwable t) { return null; }
    }

    /** ContextWrapper with a dotted package name and self as application context. */
    private static Context fixedContext(final Context base, final String pkg) {
        final ApplicationInfo info;
        ApplicationInfo tmp;
        try { tmp = new ApplicationInfo(base.getApplicationInfo()); }
        catch (Throwable t) { tmp = new ApplicationInfo(); }
        tmp.packageName = pkg;
        info = tmp;
        return new ContextWrapper(base) {
            @Override public String getPackageName() { return pkg; }
            @Override public String getOpPackageName() { return pkg; }
            @Override public ApplicationInfo getApplicationInfo() { return info; }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    /** One line: error + stage + init signatures + public API + environment. */
    private static String diag(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable r = t;
        while (r.getCause() != null) r = r.getCause();
        sb.append(r.getClass().getSimpleName()).append(": ").append(r.getMessage());
        sb.append(" | stage=").append(stage);
        // top stack frames of the root cause (where it actually threw)
        StackTraceElement[] st = r.getStackTrace();
        sb.append(" | AT:");
        for (int i = 0; i < Math.min(6, st.length); i++) {
            sb.append(' ').append(st[i].getClassName()).append('.').append(st[i].getMethodName())
              .append(':').append(st[i].getLineNumber());
        }
        try {
            for (Method m : Class.forName("com.seres.adapter.SeresPlatformAdapter").getDeclaredMethods()) {
                if (!m.getName().equals("init")) continue;
                sb.append(" | INIT(");
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) { if (i > 0) sb.append(','); sb.append(ps[i].getName()); }
                sb.append(')');
            }
        } catch (Throwable ignore) {}
        sb.append(" | API:");
        try {
            for (Method m : Class.forName("com.seres.adapter.SeresPlatformAdapter").getDeclaredMethods()) {
                sb.append(' ').append(m.getName()).append('(');
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(ps[i].getSimpleName());
                }
                sb.append(')');
            }
        } catch (Throwable e) {
            sb.append(" <no-api:").append(e.getClass().getSimpleName()).append('>');
        }
        sb.append(" | sysCtx=").append(systemContext() != null)
          .append(" looper=").append(Looper.getMainLooper() != null);
        return sb.toString();
    }
}
