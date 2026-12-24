import android.os.IBinder;
import android.os.Binder;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

/**
 * EvoCar РІР‚вЂќ РЎвЂЎРЎвЂљР ВµР Р…Р С‘Р Вµ РЎРѓР Р†Р С•Р в„–РЎРѓРЎвЂљР Р† Р СР В°РЎв‚¬Р С‘Р Р…РЎвЂ№ Р Р…Р В°Р С—РЎР‚РЎРЏР СРЎС“РЎР‹ РЎвЂЎР ВµРЎР‚Р ВµР В· CarService (ICarProperty),
 * Р В±Р ВµР В· AdbShell Р С‘ Р В±Р ВµР В· РЎвЂ¦РЎС“Р С”Р С•Р Р†. Р вЂ”Р В°Р С—РЎС“РЎРѓР С”Р В°Р ВµРЎвЂљРЎРѓРЎРЏ Р С”Р В°Р С” app_process Р С•РЎвЂљ root:
 *
 *   CLASSPATH=/data/local/tmp/evodeck/evo.dex \
 *     app_process /system/bin EvoCar list
 *   ... EvoCar get <propId> [areaId]
 *
 * propId РІР‚вЂќ Р Т‘Р ВµРЎРѓРЎРЏРЎвЂљР С‘РЎвЂЎР Р…РЎвЂ№Р в„– Р С‘Р В»Р С‘ 0x-hex. Р СљР С•Р Т‘Р ВµР В»РЎРЉ: ServiceManager -> ICar -> getCarService("property")
 * -> ICarProperty.getPropertyList()/getCarPropertyValue(id, area). Р вЂ™РЎвЂ№Р Р†Р С•Р Т‘Р С‘РЎвЂљ РЎРѓРЎвЂљРЎР‚Р С•Р С”Р С‘ EVOCAR_*.
 */
public final class EvoCar {

    public static void main(String[] args) {
        try {
            if (args.length == 0) { usage(); return; }
            if (args.length > 1 && args[0].equals("serve") && args[1].equals("learn")) { serveLearn(args); return; }
            Object prop = carProperty();
            switch (args[0]) {
                case "list":  list(prop); break;
                case "dump":  dump(prop); break;
                case "watch": watch(prop, args); break;
                case "watchhz": watchHz(prop, args); break;
                case "stream": stream(prop, args); break;
                case "watchall": watchAll(prop, args); break;
                case "get":   get(prop, args); break;
                case "methods": methods(prop); break;
                case "set":   set(prop, args); break;
                case "serve": {
                    int fog = args.length > 1 ? parseId(args[1]) : FOG_ID;
                    // INT32 вендорской группы: другой тип или системное свойство командой лампы не бывает.
                    if (fog >>> 16 != 0x2140) { usage(); break; }
                    serve(prop, fog, args.length > 1);
                    break;
                }
                default:      usage();
            }
        } catch (Throwable t) {
            System.out.println("EVOCAR_FAIL " + rootMsg(t));
        }
    }

    private static void usage() {
        System.out.println("EVOCAR_USAGE EvoCar <list | dump | watch <sec> <id...> | watchhz <sec> <ms> <id...> | stream <ms> <id...> | set <id> <area> <type> <value> | get <propId> [areaId] | serve [fogId] | serve learn [limitSec] [idleSec]>");
    }

    /** ServiceManager -> ICar.Stub -> getCarService("property") -> ICarProperty.Stub. */
    private static Object carProperty() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder car = (IBinder) sm.getMethod("getService", String.class).invoke(null, "car_service");
        if (car == null) throw new IllegalStateException("car_service not registered");

        Object iCar = asInterface("android.car.ICar$Stub", car);
        Method getCarService = Class.forName("android.car.ICar").getMethod("getCarService", String.class);
        IBinder propBinder = (IBinder) getCarService.invoke(iCar, "property");
        if (propBinder == null) throw new IllegalStateException("getCarService(property) returned null");

        return asInterface("android.car.hardware.property.ICarProperty$Stub", propBinder);
    }

    private static Object asInterface(String stub, IBinder b) throws Exception {
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    private static void list(Object prop) throws Exception {
        Object configs = prop.getClass().getMethod("getPropertyList").invoke(prop);
        int n = 0;
        if (configs instanceof List) {
            for (Object cfg : (List<?>) configs) {
                int id = (int) cfg.getClass().getMethod("getPropertyId").invoke(cfg);
                System.out.println("EVOCAR_PROP " + hex(id));
                n++;
            }
        }
        System.out.println("EVOCAR_LIST count=" + n);
    }

    /**
     * watch <seconds> <id> [id ...] РІР‚вЂќ Р С—Р ВµРЎвЂЎР В°РЎвЂљР В°Р ВµРЎвЂљ Р В·Р Р…Р В°РЎвЂЎР ВµР Р…Р С‘РЎРЏ Р Р†РЎвЂ№Р В±РЎР‚Р В°Р Р…Р Р…РЎвЂ№РЎвЂ¦ РЎРѓР Р†Р С•Р в„–РЎРѓРЎвЂљР Р† РЎР‚Р В°Р В· Р Р† РЎРѓР ВµР С”РЎС“Р Р…Р Т‘РЎС“.
     * Р СњРЎС“Р В¶Р ВµР Р… Р Т‘Р В»РЎРЏ РЎРѓР С•Р С—Р С•РЎРѓРЎвЂљР В°Р Р†Р В»Р ВµР Р…Р С‘РЎРЏ vendor propId РЎРѓ РЎРѓР С‘Р С–Р Р…Р В°Р В»Р В°Р СР С‘ Р С—Р С• РЎР‚Р ВµР В°Р С”РЎвЂ Р С‘Р С‘ Р СР В°РЎв‚¬Р С‘Р Р…РЎвЂ№.
     */
    /** watchall <seconds> РІР‚вЂќ Р С—Р ВµРЎвЂЎР В°РЎвЂљР В°Р ВµРЎвЂљ РЎвЂљР С•Р В»РЎРЉР С”Р С• Р С‘Р В·Р СР ВµР Р…Р ВµР Р…Р С‘РЎРЏ Р В»РЎР‹Р В±РЎвЂ№РЎвЂ¦ РЎРѓР Р†Р С•Р в„–РЎРѓРЎвЂљР Р†. */
    private static void watchAll(Object prop, String[] args) throws Exception {
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 30;
        Object configs = prop.getClass().getMethod("getPropertyList").invoke(prop);
        if (!(configs instanceof List)) { System.out.println("EVOCAR_WATCHALL none"); return; }
        java.util.HashMap<String, String> prev = new java.util.HashMap<>();
        // Monotonic deadline: a wall-clock jump (NTP/GPS after boot) must not end or stretch the watch.
        long end = android.os.SystemClock.elapsedRealtime() + seconds * 1000L;
        while (android.os.SystemClock.elapsedRealtime() < end) {
            for (Object cfg : (List<?>) configs) {
                int id;
                try { id = (int) cfg.getClass().getMethod("getPropertyId").invoke(cfg); }
                catch (Throwable t) { continue; }
                int[] areas = (int[]) call(cfg, "getAreaIds");
                if (areas == null || areas.length == 0) areas = new int[]{0};
                for (int area : areas) {
                    String key = id + ":" + area;
                    String v;
                    try { v = fmt(readValue(prop, id, area)); }
                    catch (Throwable t) { continue; }
                    if (prev.containsKey(key) && !v.equals(prev.get(key))) {
                        System.out.println("EVOCAR_CHG id=" + hex(id) + " area=" + area
                                + " " + prev.get(key) + " -> " + v);
                    }
                    prev.put(key, v);
                }
            }
            Thread.sleep(500);
        }
        System.out.println("EVOCAR_WATCHALL_END");
    }

    private static void watch(Object prop, String[] args) throws Exception {
        if (args.length < 3) { usage(); return; }
        int seconds = Integer.parseInt(args[1]);
        int[] ids = new int[args.length - 2];
        for (int i = 2; i < args.length; i++) ids[i - 2] = parseId(args[i]);
        watchLoop(prop, seconds, 1000, ids);
    }

    /** watchhz <sec> <ms> <id...> вЂ” РІС‹СЃРѕРєРѕС‡Р°СЃС‚РѕС‚РЅР°СЏ Р·Р°РїРёСЃСЊ РґР»СЏ РєР°Р»РёР±СЂРѕРІРєРё СЃС‚РѕРїРѕРІ. */
    private static void watchHz(Object prop, String[] args) throws Exception {
        if (args.length < 4) { usage(); return; }
        int seconds = Integer.parseInt(args[1]);
        int ms = Math.max(50, Math.min(5000, Integer.parseInt(args[2])));
        int[] ids = new int[args.length - 3];
        for (int i = 3; i < args.length; i++) ids[i - 3] = parseId(args[i]);
        watchLoop(prop, seconds, ms, ids);
    }

    private static void watchLoop(Object prop, int seconds, int ms, int[] ids) throws Exception {
        // Monotonic deadline (watchhz 86400 lives for hours): t= below stays wall-clock.
        long end = android.os.SystemClock.elapsedRealtime() + seconds * 1000L;
        while (android.os.SystemClock.elapsedRealtime() < end) {
            long t = System.currentTimeMillis();
            StringBuilder sb = new StringBuilder("EVOCAR_T t=").append(t);
            for (int id : ids) {
                String v;
                try { v = fmt(readValue(prop, id, 0)); }
                catch (Throwable e) { v = "ERR"; }
                sb.append(" ").append(hex(id)).append("=").append(v);
            }
            System.out.println(sb);
            System.out.flush();
            if (System.out.checkError()) return;
            Thread.sleep(ms);
        }
    }

    /**
     * stream <ms> <id...> - как watchhz, но без срока: живет, пока открыт stdin/stdout.
     * Клиент (EvoDeck) читает stdout через один adb-shell и закрывает его при stop.
     */
    private static void stream(Object prop, String[] args) throws Exception {
        if (args.length < 3) { usage(); return; }
        final int ms = Math.max(100, Math.min(5000, Integer.parseInt(args[1])));
        final int[] ids = new int[args.length - 2];
        for (int i = 2; i < args.length; i++) ids[i - 2] = parseId(args[i]);

        Thread eof = new Thread(() -> {
            try {
                while (System.in.read() >= 0) { }
            } catch (Throwable ignored) {
            }
            System.exit(0);
        }, "stdin-eof");
        eof.setDaemon(true);
        eof.start();

        System.out.println("EVOCAR_STREAM pid=" + android.os.Process.myPid()
                + " ms=" + ms + " n=" + ids.length);
        System.out.flush();

        int allErr = 0;
        while (true) {
            long t0 = android.os.SystemClock.uptimeMillis();
            StringBuilder sb = new StringBuilder("EVOCAR_T t=").append(System.currentTimeMillis());
            int errs = 0;
            for (int id : ids) {
                String v;
                try {
                    v = fmt(readValue(prop, id, 0));
                } catch (Throwable e) {
                    v = "ERR";
                    errs++;
                }
                sb.append(' ').append(hex(id)).append('=').append(v);
            }
            System.out.println(sb);
            System.out.flush();
            if (System.out.checkError()) System.exit(2);
            allErr = (errs == ids.length) ? allErr + 1 : 0;
            if (allErr >= 25) {
                System.out.println("EVOCAR_FAIL all ERR");
                System.out.flush();
                System.exit(3);
            }
            long sleep = ms - (android.os.SystemClock.uptimeMillis() - t0);
            if (sleep > 0) Thread.sleep(sleep);
        }
    }

    private static Object configs(Object prop) throws Exception {
        return prop.getClass().getMethod("getPropertyList").invoke(prop);
    }

    private static void dump(Object prop) throws Exception { dump(prop, configs(prop)); }

    private static void dump(Object prop, Object configs) throws Exception {
        if (!(configs instanceof List)) { System.out.println("EVOCAR_DUMP none"); return; }
        for (Object cfg : (List<?>) configs) {
            int id = (int) cfg.getClass().getMethod("getPropertyId").invoke(cfg);
            Object type = call(cfg, "getPropertyType");
            Object access = call(cfg, "getAccess");
            Object change = call(cfg, "getChangeMode");
            Object min = call(cfg, "getMinValue");
            Object max = call(cfg, "getMaxValue");
            int[] areas = (int[]) call(cfg, "getAreaIds");
            StringBuilder sb = new StringBuilder();
            sb.append("EVOCAR_DUMP id=").append(hex(id))
              .append(" type=").append(type)
              .append(" access=").append(access)
              .append(" change=").append(change)
              .append(" min=").append(min)
              .append(" max=").append(max)
              .append(" areas=");
            if (areas == null || areas.length == 0) {
                sb.append("[0]");
                areas = new int[]{0};
            } else {
                sb.append(java.util.Arrays.toString(areas));
            }
            System.out.println(sb);
            for (int area : areas) {
                try {
                    Object v = readValue(prop, id, area);
                    System.out.println("EVOCAR_VALUE id=" + hex(id) + " area=" + area + " value=" + fmt(v));
                } catch (Throwable t) {
                    System.out.println("EVOCAR_VALUE_ERROR id=" + hex(id) + " area=" + area + " " + rootMsg(t));
                }
            }
        }
        System.out.println("EVOCAR_DUMP_END");
    }

    private static Object call(Object o, String name) {
        try { return o.getClass().getMethod(name).invoke(o); }
        catch (Throwable t) { return null; }
    }

    private static String fmt(Object v) {
        if (v == null) return "null";
        if (v instanceof int[]) return java.util.Arrays.toString((int[]) v);
        if (v instanceof float[]) return java.util.Arrays.toString((float[]) v);
        if (v instanceof byte[]) return java.util.Arrays.toString((byte[]) v);
        if (v instanceof Object[]) return java.util.Arrays.deepToString((Object[]) v);
        return String.valueOf(v);
    }

    private static Object readValue(Object prop, int id, int area) throws Exception {
        Method m;
        try { m = prop.getClass().getMethod("getCarPropertyValue", int.class, int.class); }
        catch (NoSuchMethodException e) { m = prop.getClass().getMethod("getProperty", int.class, int.class); }
        Object value = m.invoke(prop, id, area);
        return value == null ? null : value.getClass().getMethod("getValue").invoke(value);
    }

    private static void get(Object prop, String[] args) throws Exception {        if (args.length < 2) { usage(); return; }
        int id = parseId(args[1]);
        int area = args.length > 2 ? parseId(args[2]) : 0;
        Method m;
        try { m = prop.getClass().getMethod("getCarPropertyValue", int.class, int.class); }
        catch (NoSuchMethodException e) { m = prop.getClass().getMethod("getProperty", int.class, int.class); }
        Object value = m.invoke(prop, id, area);
        Object v = value == null ? null : value.getClass().getMethod("getValue").invoke(value);
        System.out.println("EVOCAR_VALUE id=" + hex(id) + " area=" + area + " value=" + fmt(v));
    }

    /** РџРµС‡Р°С‚Р°РµС‚ РјРµС‚РѕРґС‹ ICarProperty РґР»СЏ РїРѕРґР±РѕСЂР° СЃРёРіРЅР°С‚СѓСЂС‹ Р·Р°РїРёСЃРё. */
    private static void methods(Object prop) {
        for (Method m : prop.getClass().getMethods()) {
            System.out.println("EVOCAR_METHOD " + m);
        }
    }

    /** set <id> <area> <int|float|bool> <value> - write a CarProperty. */
    private static void set(Object prop, String[] args) throws Exception {
        if (args.length < 5) { usage(); return; }
        int id = parseId(args[1]);
        int area = parseId(args[2]);
        String type = args[3].toLowerCase();
        Object value = parseValue(type, args[4]);
        setProp(prop, id, area, type, args[4]);
        System.out.println("EVOCAR_SET id=" + hex(id) + " area=" + area + " value=" + value);
    }

    private static Object parseValue(String type, String raw) {
        if (type.equals("float")) return Float.parseFloat(raw);
        // Boolean.parseBoolean("1") is false: `set <id> <area> bool 1` silently wrote false.
        if (type.equals("bool")) return "1".equals(raw.trim()) || Boolean.parseBoolean(raw.trim());
        return Integer.parseInt(raw);
    }

    /** Shared write path for one-shot `set` and the persistent `serve` loop. */
    private static void setProp(Object prop, int id, int area, String type, String raw) throws Exception {
        Object value = parseValue(type, raw);
        Class<?> cpv = Class.forName("android.car.hardware.CarPropertyValue");
        Object cv;
        try {
            cv = cpv.getConstructor(int.class, int.class, Object.class)
                    .newInstance(id, area, value);
        } catch (NoSuchMethodException e) {
            for (java.lang.reflect.Constructor<?> c : cpv.getConstructors()) {
                System.out.println("EVOCAR_CTOR " + c);
            }
            throw e;
        }
        Class<?> listener = Class.forName("android.car.hardware.property.ICarPropertyEventListener");
        Method m = prop.getClass().getMethod("setProperty", cpv, listener);
        m.invoke(prop, cv, writeListener(listener));
    }

    /** One listener per process, as CarPropertyManager does (see writeListener). */
    private static Object writeListener;

    /**
     * AOSP 11 CarPropertyService.setProperty keeps a Client (linkToDeath) per listener binder until
     * that binder dies; a new Binder per write leaked one Client in CarService and one JNI
     * global ref here per write in the long-lived serve loop.
     */
    private static synchronized Object writeListener(Class<?> listener) {
        if (writeListener == null) {
            final Binder binder = new Binder();
            writeListener = Proxy.newProxyInstance(
                    listener.getClassLoader(),
                    new Class<?>[]{listener},
                    (proxy, method, a) -> "asBinder".equals(method.getName()) ? binder : null);
        }
        return writeListener;
    }

    /**
     * serve - persistent stdin/stdout command loop for fast writes (blink mode).
     *
     * Commands: `set <id> <area> <type> <value>`, `get <id> [area]`, `ping`,
     * `watchdog <ms>`, `quit`. A watchdog turns the rear fog lamp off if the
     * controller stops sending pings while the lamp is on.
     */
    private static final int FOG_ID = 0x214002e1;

    /**
     * serve <fogId> — то же для команды, выученной на этой машине: сторож и гашение при выходе работают по ней, а `set`
     * принимается только для неё и только 1/2.
     */
    private static void serve(Object prop, final int fogId, boolean only) throws Exception {
        final java.io.BufferedReader in =
                new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
        // Monotonic clock: wall clock jumps during NTP must not delay the failsafe.
        final long[] lastCmd = {android.os.SystemClock.elapsedRealtime()};
        final boolean[] lastOn = {false};
        final int[] watchdogMs = {5000};
        final Object stateLock = new Object();
        final int fogArea = 0;
        // Re-acquired after a CarService restart, otherwise every later set and the
        // failsafe itself failed with DeadObjectException for the rest of the session.
        final java.util.concurrent.atomic.AtomicReference<Object> live =
                new java.util.concurrent.atomic.AtomicReference<>(prop);

        Thread wd = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
                synchronized (stateLock) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (lastOn[0] && now - lastCmd[0] > watchdogMs[0]) {
                        try {
                            setPropLive(live, fogId, fogArea, "int", "2");
                            lastOn[0] = false;
                            System.out.println("EVOCAR_FAILSAFE");
                            System.out.flush();
                        } catch (Throwable t) {
                            System.out.println("EVOCAR_FAILSAFE_FAIL " + rootMsg(t));
                            System.out.flush();
                        }
                    }
                }
            }
        });
        wd.setDaemon(true);
        wd.start();

        System.out.println(only ? "EVOCAR_READY fog=" + hex(fogId) : "EVOCAR_READY");
        System.out.flush();
        // finally: a stdin read error (not only EOF/quit) must not leave our lamp on.
        try {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                synchronized (stateLock) {
                    lastCmd[0] = android.os.SystemClock.elapsedRealtime();
                }
                if (line.equals("quit")) break;
                if (line.equals("ping")) {
                    System.out.println("EVOCAR_PONG");
                    System.out.flush();
                    continue;
                }
                if (line.startsWith("watchdog ")) {
                    synchronized (stateLock) {
                        try {
                            watchdogMs[0] = Math.max(1000, Integer.parseInt(line.substring(9).trim()));
                        } catch (Throwable ignored) {
                        }
                        System.out.println("EVOCAR_WATCHDOG " + watchdogMs[0]);
                    }
                    System.out.flush();
                    continue;
                }
                String[] a = line.split("\\s+");
                try {
                    if (a[0].equals("set") && a.length >= 5) {
                        int id = parseId(a[1]);
                        int area = parseId(a[2]);
                        String type = a[3].toLowerCase();
                        Object value = parseValue(type, a[4]);
                        if (only && !(id == fogId && area == fogArea && type.equals("int") && ("1".equals(a[4]) || "2".equals(a[4]))))
                            throw new IllegalArgumentException("only " + hex(fogId) + " 1|2");
                        synchronized (stateLock) {
                            setPropLive(live, id, area, type, a[4]);
                            if (id == fogId && area == fogArea) {
                                lastOn[0] = value instanceof Integer && (Integer) value == 1;
                            }
                            lastCmd[0] = android.os.SystemClock.elapsedRealtime();
                        }
                        System.out.println("EVOCAR_SET id=" + hex(id) + " area=" + area + " value=" + value);
                    } else if (a[0].equals("get") && a.length >= 2) {
                        int id = parseId(a[1]);
                        int area = a.length > 2 ? parseId(a[2]) : 0;
                        Object v = readValueLive(live, id, area);
                        System.out.println("EVOCAR_VALUE id=" + hex(id) + " area=" + area + " value=" + fmt(v));
                    } else {
                        System.out.println("EVOCAR_FAIL usage");
                    }
                } catch (Throwable t) {
                    System.out.println("EVOCAR_FAIL " + rootMsg(t));
                }
                System.out.flush();
            }
        } finally {
            synchronized (stateLock) {
                if (lastOn[0]) {
                    try {
                        setPropLive(live, fogId, fogArea, "int", "2");
                        lastOn[0] = false;
                        System.out.println("EVOCAR_OFF_ON_EXIT");
                        System.out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /**
     * serve learn [limitSec] [idleSec] — долгоживущее чтение для «Обучения действиям»: один процесс на сеанс
     * вместо запуска на каждый снимок. Только чтение: команды записи здесь нет, фонарь ПТФ не трогается.
     *
     * stdin:  `<n> dump`, `<n> get <id> [area]`, `ping`, `quit`.
     * stdout: `EVOCAR_READY learn=1 …`, на команду — `EVOCAR_BEGIN <n>` … `EVOCAR_END <n>`, ошибка внутри —
     * `EVOCAR_FAIL …`; `EVOCAR_PONG`; перед выходом — `EVOCAR_BYE <причина>`.
     *
     * Процесс не переживает клиента: закрытый stdin, молчание дольше idleSec и срок limitSec завершают его, даже если
     * основной поток застрял в binder. Поэтому stdin читается отдельно и начинает читаться до обращения к CarService.
     */
    private static void serveLearn(String[] args) throws Exception {
        final long limitMs = seconds(args, 2, 2400, 1, 3600);
        final long idleMs = seconds(args, 3, 60, 1, 600);
        final long start = android.os.SystemClock.elapsedRealtime();
        final java.util.concurrent.atomic.AtomicLong heard = new java.util.concurrent.atomic.AtomicLong(start);
        final java.util.concurrent.LinkedBlockingQueue<String> queue = new java.util.concurrent.LinkedBlockingQueue<>();

        Thread in = new Thread(() -> {
            String why = "eof";
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                String line;
                while ((line = r.readLine()) != null) {
                    heard.set(android.os.SystemClock.elapsedRealtime());
                    line = line.trim();
                    if (line.equals("quit")) { why = "quit"; break; }
                    // Отвечает этот поток: снимок идёт секунды, а клиент должен видеть, что процесс жив.
                    if (line.equals("ping")) say("EVOCAR_PONG");
                    else if (!line.isEmpty()) queue.add(line);
                }
            } catch (Throwable t) {
                why = "stdin " + rootMsg(t);
            }
            bye(why);
        }, "learn-stdin");
        in.setDaemon(true);
        in.start();

        Thread guard = new Thread(() -> {
            while (true) {
                try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - start > limitMs) bye("limit");
                if (now - heard.get() > idleMs) bye("idle");
            }
        }, "learn-guard");
        guard.setDaemon(true);
        guard.start();

        Object prop = carProperty();
        // Список свойств берём сразу, пока открыто окно SELinux; дальше нужны только чтения значений.
        Object configs = configs(prop);
        say("EVOCAR_READY learn=1 pid=" + android.os.Process.myPid() + " limit=" + limitMs / 1000 + " idle=" + idleMs / 1000);

        while (true) {
            String[] a = queue.take().split("\\s+");
            say("EVOCAR_BEGIN " + a[0]);
            try {
                if (a.length == 2 && a[1].equals("dump")) dump(prop, configs);
                else if ((a.length == 3 || a.length == 4) && a[1].equals("get")) {
                    int id = parseId(a[2]);
                    int area = a.length > 3 ? parseId(a[3]) : 0;
                    say("EVOCAR_VALUE id=" + hex(id) + " area=" + area + " value=" + fmt(readValue(prop, id, area)));
                } else say("EVOCAR_FAIL usage");
            } catch (Throwable t) {
                say("EVOCAR_FAIL " + rootMsg(t));
            }
            // CarService перезапущен: снимок неполный, а его ошибки по свойствам похожи на обычные.
            boolean lost = !((android.os.IInterface) prop).asBinder().isBinderAlive();
            if (lost) say("EVOCAR_FAIL car_service restarted");
            say("EVOCAR_END " + a[0]);
            if (System.out.checkError()) bye("stdout");
            if (lost) {
                // При Enforcing новый binder без окна не дадут: тогда честно выходим.
                try {
                    prop = carProperty();
                    configs = configs(prop);
                } catch (Throwable t) {
                    bye("car_service " + rootMsg(t));
                }
            }
        }
    }

    private static long seconds(String[] args, int i, int def, int min, int max) {
        int v = def;
        try { if (args.length > i) v = Integer.parseInt(args[i]); } catch (NumberFormatException ignored) { }
        return Math.max(min, Math.min(max, v)) * 1000L;
    }

    private static void say(String line) {
        System.out.println(line);
        System.out.flush();
    }

    /** Выход без ожидания: вывод могли не читать, и запись в него держит замок System.out. */
    private static void bye(String why) {
        Thread t = new Thread(() -> say("EVOCAR_BYE " + why), "learn-bye");
        t.setDaemon(true);
        t.start();
        try { t.join(500); } catch (InterruptedException ignored) { }
        Runtime.getRuntime().halt(0);
    }

    /** Write through the live proxy; on a dead CarService re-acquire once and retry (level set). */
    private static void setPropLive(java.util.concurrent.atomic.AtomicReference<Object> live,
                                    int id, int area, String type, String raw) throws Exception {
        try {
            setProp(live.get(), id, area, type, raw);
        } catch (Throwable t) {
            if (!isDead(t)) throw t;
            live.set(carProperty());
            setProp(live.get(), id, area, type, raw);
        }
    }

    private static Object readValueLive(java.util.concurrent.atomic.AtomicReference<Object> live,
                                        int id, int area) throws Exception {
        try {
            return readValue(live.get(), id, area);
        } catch (Throwable t) {
            if (!isDead(t)) throw t;
            live.set(carProperty());
            return readValue(live.get(), id, area);
        }
    }

    private static boolean isDead(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof android.os.DeadObjectException) return true;
        }
        return false;
    }

    private static int parseId(String s) {
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) return (int) Long.parseLong(s.substring(2), 16);
        return (int) Long.parseLong(s);
    }

    private static String hex(int v) { return "0x" + Integer.toHexString(v); }

    private static String rootMsg(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}


