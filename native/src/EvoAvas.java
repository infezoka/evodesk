import java.lang.reflect.Method;

import dalvik.system.DexClassLoader;

/**
 * EvoAvas — управление звуком AVAS (Acoustic Vehicle Alerting System) через
 * вендорный HIDL-интерфейс vendor.ts.automotive.audiocontrol@1.0::IAudioControl.
 *
 * Запуск: app_process /system/bin EvoAvas set 0|1 | get
 *   0 — выключить (заглушить), 1 — включить (штатный режим).
 * Классы HIDL лежат в /system/framework/vendor.ts.automotive.audiocontrol-V1.0-java.jar
 * (внутри classes.dex), грузим DexClassLoader и вызываем через рефлексию.
 */
public class EvoAvas {
    private static final String JAR = "/system/framework/vendor.ts.automotive.audiocontrol-V1.0-java.jar";
    private static final String IFACE = "vendor.ts.automotive.audiocontrol.V1_0.IAudioControl";
    private static final String OPT_DIR = "/data/local/tmp/evodeck";

    public static void main(String[] args) {
        if (args == null || args.length == 0) {
            System.out.println("AVAS_FAIL usage: EvoAvas set 0|1 | get");
            return;
        }
        String cmd = args[0];
        try {
            DexClassLoader cl = new DexClassLoader(JAR, OPT_DIR, null, ClassLoader.getSystemClassLoader());
            Class<?> iface = Class.forName(IFACE, true, cl);
            Method getService = iface.getMethod("getService", String.class);
            Object svc = getService.invoke(null, "default");
            if (svc == null) {
                System.out.println("AVAS_FAIL getService(default)=null");
                return;
            }
            if ("get".equals(cmd)) {
                for (String name : new String[]{"getAvasMode", "getAvasState"}) {
                    try {
                        Method m = iface.getMethod(name);
                        Object v = m.invoke(svc);
                        System.out.println("AVAS_OK " + name + "=" + v);
                        return;
                    } catch (NoSuchMethodException ignored) {
                    }
                }
                System.out.println("AVAS_OK service=default (getter not found)");
                return;
            }
            int mode;
            if ("on".equals(cmd)) {
                mode = 1;
            } else if ("off".equals(cmd)) {
                mode = 0;
            } else if ("set".equals(cmd) && args.length > 1) {
                mode = Integer.parseInt(args[1]);
            } else {
                System.out.println("AVAS_FAIL bad command: " + cmd);
                return;
            }
            Method setAvasMode = iface.getMethod("setAvasMode", int.class);
            setAvasMode.invoke(svc, mode);
            System.out.println("AVAS_OK setAvasMode(" + mode + ")");
        } catch (Throwable t) {
            Throwable c = t;
            while (c.getCause() != null && c.getCause() != c) c = c.getCause();
            System.out.println("AVAS_FAIL " + c);
        }
    }
}
