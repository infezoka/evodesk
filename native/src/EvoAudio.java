import android.os.IBinder;

import java.lang.reflect.Method;

import dalvik.system.DexClassLoader;

/**
 * EvoAudio - громкость штатных звуков через car_service.
 *
 * Команды:
 *   EvoAudio chime get|0|1|2    - Chime Volume (поворотники/радар), ICarAudioControl index 5, 0..2
 *   EvoAudio notify get|0..100  - уведомления/системные предупреждения: ICarAudio,
 *                                 группа для USAGE_NOTIFICATION (5), 0..100
 *   EvoAudio media get|up|down|mute|0..100 - громкость музыки: ICarAudio,
 *                                 группа для USAGE_MEDIA (1), 0..100 (шаг 5% шкалы)
 *   EvoAudio list               - только чтение: все группы громкости и регуляторы прошивки
 *   EvoAudio alarm|ring|system|safety|vehicle get|0..100 - группа своего usage (см. SOUND_USAGES);
 *                                 запись запрещена, если группа общая с музыкой
 *   EvoAudio usage N get|значение  - диагностика: группа, к которой привязан usage N
 *   EvoAudio group ID get|значение - диагностика: группа по номеру; группа с музыкой - только чтение
 *   EvoAudio touch|lock|unlock get|0|1 - звук касаний и подтверждения замков, ICarAudioControl 6/8/7
 *
 * Запускать в домене shell: runcon u:r:shell:s0 sh -c 'CLASSPATH=<dex> app_process ...'
 * (из su домена binder-вызов car_service недоступен). Классы android.car берутся
 * из /system/framework/android.car.jar и ts-enhancedaudio-foundation-lib.jar.
 */
public class EvoAudio {
    private static final String CAR_JAR = "/system/framework/android.car.jar";
    private static final String ENH_JAR = "/system/framework/ts-enhancedaudio-foundation-lib.jar";
    private static final int INDEX_CHIME_VOLUME = 5;
    /** Номера - из вендорного android.car.media.SaiCarAudioControl; 5 проверен на машине. */
    private static final String[] SWITCH_KEYS = {"touch", "unlock", "lock"};
    private static final int[] SWITCH_INDEXES = {6, 7, 8};
    private static final int CONTROL_TYPE_BOOL = 1;
    /** Usage из android.media.AudioAttributes (Android 11; 1001/1002 - системные). */
    private static final String[] SOUND_KEYS = {"alarm", "ring", "system", "safety", "vehicle"};
    private static final int[] SOUND_USAGES = {4, 6, 13, 1001, 1002};
    private static final int USAGE_NOTIFICATION = 5;
    private static final int USAGE_MEDIA = 1;
    private static final int ZONE = 0;
    private static final String MUTE_PREV = "/data/local/tmp/evodeck/run/media-mute-prev";

    private static Object asInterface(DexClassLoader cl, String cls, Object binder) throws Exception {
        Class<?> stub = Class.forName(cls + "$Stub", true, cl);
        Method m = stub.getMethod("asInterface", IBinder.class);
        return m.invoke(null, binder);
    }

    private static Object carService(DexClassLoader cl) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder carBinder = (IBinder) sm.getMethod("getService", String.class)
                .invoke(null, "car_service");
        if (carBinder == null) throw new IllegalStateException("no car_service");
        return asInterface(cl, "android.car.ICar", carBinder);
    }

    private static void chime(DexClassLoader cl, Object iCar, String arg) throws Exception {
        Object enhBinder = iCar.getClass().getMethod("getCarService", String.class)
                .invoke(iCar, "enhanced_audio");
        if (enhBinder == null) throw new IllegalStateException("no enhanced_audio");
        Object enh = asInterface(cl, "android.car.media.ICarEnhancedAudio", enhBinder);
        Object cac = enh.getClass().getMethod("getCarAudioControlInstance").invoke(enh);
        if (cac == null) throw new IllegalStateException("no audio control");
        Class<?> cc = cac.getClass();
        int cur = (int) cc.getMethod("getIntegerValue", int.class).invoke(cac, INDEX_CHIME_VOLUME);
        int[] range = (int[]) cc.getMethod("getIntegerValueRange", int.class)
                .invoke(cac, INDEX_CHIME_VOLUME);
        int min = range != null && range.length > 0 ? range[0] : 0;
        int max = range != null && range.length > 1 ? range[1] : 2;
        if (!"get".equals(arg)) {
            int v = Math.max(min, Math.min(max, Integer.parseInt(arg)));
            cc.getMethod("setIntegerValue", int.class, int.class)
                    .invoke(cac, INDEX_CHIME_VOLUME, v);
            cur = (int) cc.getMethod("getIntegerValue", int.class).invoke(cac, INDEX_CHIME_VOLUME);
        }
        System.out.println("AUDIO_OK chime=" + cur + " min=" + min + " max=" + max);
    }

    private static void notifyVol(DexClassLoader cl, Object iCar, String arg) throws Exception {
        Object audioBinder = iCar.getClass().getMethod("getCarService", String.class)
                .invoke(iCar, "audio");
        if (audioBinder == null) throw new IllegalStateException("no audio service");
        Object ca = asInterface(cl, "android.car.media.ICarAudio", audioBinder);
        Class<?> cc = ca.getClass();
        int gid = (int) cc.getMethod("getVolumeGroupIdForUsage", int.class, int.class)
                .invoke(ca, ZONE, USAGE_NOTIFICATION);
        if (gid < 0) throw new IllegalStateException("no notification group");
        int min = (int) cc.getMethod("getGroupMinVolume", int.class, int.class)
                .invoke(ca, ZONE, gid);
        int max = (int) cc.getMethod("getGroupMaxVolume", int.class, int.class)
                .invoke(ca, ZONE, gid);
        int cur = (int) cc.getMethod("getGroupVolume", int.class, int.class)
                .invoke(ca, ZONE, gid);
        if (!"get".equals(arg)) {
            int v = Math.max(min, Math.min(max, Integer.parseInt(arg)));
            cc.getMethod("setGroupVolume", int.class, int.class, int.class, int.class)
                    .invoke(ca, ZONE, gid, v, 0);
            cur = (int) cc.getMethod("getGroupVolume", int.class, int.class)
                    .invoke(ca, ZONE, gid);
        }
        System.out.println("AUDIO_OK notify=" + cur + " min=" + min + " max=" + max);
    }

    private static void mediaVol(DexClassLoader cl, Object iCar, String arg, String extra) throws Exception {
        Object audioBinder = iCar.getClass().getMethod("getCarService", String.class)
                .invoke(iCar, "audio");
        if (audioBinder == null) throw new IllegalStateException("no audio service");
        Object ca = asInterface(cl, "android.car.media.ICarAudio", audioBinder);
        Class<?> cc = ca.getClass();
        int gid = (int) cc.getMethod("getVolumeGroupIdForUsage", int.class, int.class)
                .invoke(ca, ZONE, USAGE_MEDIA);
        if (gid < 0) throw new IllegalStateException("no media group");
        int min = (int) cc.getMethod("getGroupMinVolume", int.class, int.class)
                .invoke(ca, ZONE, gid);
        int max = (int) cc.getMethod("getGroupMaxVolume", int.class, int.class)
                .invoke(ca, ZONE, gid);
        int cur = (int) cc.getMethod("getGroupVolume", int.class, int.class)
                .invoke(ca, ZONE, gid);
        int target = cur;
        if ("up".equals(arg) || "down".equals(arg) || "step".equals(arg)) {
            int step = Math.max(1, (max - min) / 20);
            if ("step".equals(arg)) {
                int count = 0;
                try {
                    if (extra != null) count = Integer.parseInt(extra.trim());
                } catch (Throwable ignored) {
                }
                target = cur + count * step;
            } else {
                target = "up".equals(arg) ? cur + step : cur - step;
            }
        } else if ("mute".equals(arg)) {
            if (cur > min) {
                try {
                    java.io.FileWriter w = new java.io.FileWriter(MUTE_PREV);
                    w.write(String.valueOf(cur));
                    w.close();
                } catch (Throwable ignored) {
                }
                target = min;
            } else {
                int prev = max / 2;
                try {
                    java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(MUTE_PREV));
                    String line = r.readLine();
                    r.close();
                    if (line != null) prev = Integer.parseInt(line.trim());
                } catch (Throwable ignored) {
                }
                target = prev;
            }
        } else if (!"get".equals(arg)) {
            target = Integer.parseInt(arg);
        }
        if (!"get".equals(arg)) {
            int v = Math.max(min, Math.min(max, target));
            if (v != cur || !"step".equals(arg)) {
                cc.getMethod("setGroupVolume", int.class, int.class, int.class, int.class)
                        .invoke(ca, ZONE, gid, v, 0);
                cur = (int) cc.getMethod("getGroupVolume", int.class, int.class)
                        .invoke(ca, ZONE, gid);
            }
        }
        System.out.println("AUDIO_OK media=" + cur + " min=" + min + " max=" + max);
    }

    private static Object carAudio(DexClassLoader cl, Object iCar) throws Exception {
        Object b = iCar.getClass().getMethod("getCarService", String.class).invoke(iCar, "audio");
        if (b == null) throw new IllegalStateException("no audio service");
        return asInterface(cl, "android.car.media.ICarAudio", b);
    }

    private static Object audioControl(DexClassLoader cl, Object iCar) throws Exception {
        Object b = iCar.getClass().getMethod("getCarService", String.class).invoke(iCar, "enhanced_audio");
        if (b == null) throw new IllegalStateException("no enhanced_audio");
        Object enh = asInterface(cl, "android.car.media.ICarEnhancedAudio", b);
        Object cac = enh.getClass().getMethod("getCarAudioControlInstance").invoke(enh);
        if (cac == null) throw new IllegalStateException("no audio control");
        return cac;
    }

    private static int call(Object o, String name, int a) throws Exception {
        return (int) o.getClass().getMethod(name, int.class).invoke(o, a);
    }

    private static int call(Object o, String name, int a, int b) throws Exception {
        return (int) o.getClass().getMethod(name, int.class, int.class).invoke(o, a, b);
    }

    private static int indexOf(String[] keys, String key) {
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(key)) return i;
        return -1;
    }

    private static int number(String arg, int min, int max) {
        int v = Integer.parseInt(arg);
        if (v < min || v > max) {
            throw new IllegalArgumentException("value " + v + " out of " + min + ".." + max);
        }
        return v;
    }

    /** Группа звука по usage. Чужую (общую с музыкой) громкость под видом «сигналов» не меняем. */
    private static void soundVol(DexClassLoader cl, Object iCar, String key, int usage, String arg)
            throws Exception {
        Object ca = carAudio(cl, iCar);
        int gid = call(ca, "getVolumeGroupIdForUsage", ZONE, usage);
        if (gid < 0) throw new IllegalStateException("no group for usage " + usage);
        int min = call(ca, "getGroupMinVolume", ZONE, gid);
        int max = call(ca, "getGroupMaxVolume", ZONE, gid);
        if (!"get".equals(arg)) {
            if (gid == call(ca, "getVolumeGroupIdForUsage", ZONE, USAGE_MEDIA)) {
                throw new IllegalStateException("group " + gid + " is shared with media");
            }
            ca.getClass().getMethod("setGroupVolume", int.class, int.class, int.class, int.class)
                    .invoke(ca, ZONE, gid, number(arg, min, max), 0);
        }
        System.out.println("AUDIO_OK " + key + "=" + call(ca, "getGroupVolume", ZONE, gid)
                + " min=" + min + " max=" + max + " group=" + gid);
    }

    /** Диагностика (docs/VOLUME.md): группа по usage или по номеру. Предел - из ответа машины. */
    private static void diagnose(DexClassLoader cl, Object iCar, boolean byUsage, String idArg, String arg)
            throws Exception {
        Object ca = carAudio(cl, iCar);
        int id = number(idArg, 0, 9999);
        int gid = byUsage ? call(ca, "getVolumeGroupIdForUsage", ZONE, id) : id;
        if (gid < 0 || gid >= call(ca, "getVolumeGroupCount", ZONE)) {
            System.out.println("AUDIO_FAIL no group " + (byUsage ? "for usage " : "") + id);
            return;
        }
        int min = call(ca, "getGroupMinVolume", ZONE, gid);
        int max = call(ca, "getGroupMaxVolume", ZONE, gid);
        if (!"get".equals(arg)) {
            if (gid == call(ca, "getVolumeGroupIdForUsage", ZONE, USAGE_MEDIA)) {
                throw new IllegalStateException("group " + gid + " is shared with media");
            }
            ca.getClass().getMethod("setGroupVolume", int.class, int.class, int.class, int.class)
                    .invoke(ca, ZONE, gid, number(arg, min, max), 0);
        }
        System.out.println("AUDIO_OK " + (byUsage ? "usage=" + id + " " : "") + "group=" + gid
                + " cur=" + call(ca, "getGroupVolume", ZONE, gid) + " min=" + min + " max=" + max);
    }

    /** Выключатель 0/1. Не bool в этой прошивке - значит, под номером другое: не трогаем. */
    private static void soundSwitch(DexClassLoader cl, Object iCar, String key, int index, String arg)
            throws Exception {
        Object cac = audioControl(cl, iCar);
        if (index >= call(cac, "getCount")) throw new IllegalStateException("no control " + index);
        int type = call(cac, "getType", index);
        if (type != CONTROL_TYPE_BOOL) {
            throw new IllegalStateException("control " + index + " type=" + type + ", not a switch");
        }
        if (!"get".equals(arg)) {
            cac.getClass().getMethod("setIntegerValue", int.class, int.class)
                    .invoke(cac, index, number(arg, 0, 1));
        }
        System.out.println("AUDIO_OK " + key + "=" + call(cac, "getIntegerValue", index) + " min=0 max=1");
    }

    private static int call(Object o, String name) throws Exception {
        return (int) o.getClass().getMethod(name).invoke(o);
    }

    private static String cause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return String.valueOf(c).replaceAll("\\s+", " ");
    }

    /**
     * Всё, что умеет прошивка, без единой записи. Строки:
     *   GROUP id=1 cur=60 min=0 max=100 usages=4,5,6
     *   CTRL id=5 cur=1 min=0 max=2 type=3 flags=3 name=Chime_Volume
     *   LISTERR groups|controls причина
     */
    private static void list(DexClassLoader cl, Object iCar) {
        StringBuilder out = new StringBuilder("AUDIO_OK list");
        try {
            Object ca = carAudio(cl, iCar);
            int n = call(ca, "getVolumeGroupCount", ZONE);
            for (int g = 0; g < n; g++) {
                try {
                    int[] us = (int[]) ca.getClass()
                            .getMethod("getUsagesForVolumeGroupId", int.class, int.class).invoke(ca, ZONE, g);
                    StringBuilder u = new StringBuilder();
                    for (int i = 0; us != null && i < us.length; i++) u.append(i == 0 ? "" : ",").append(us[i]);
                    out.append("\nGROUP id=").append(g)
                            .append(" cur=").append(call(ca, "getGroupVolume", ZONE, g))
                            .append(" min=").append(call(ca, "getGroupMinVolume", ZONE, g))
                            .append(" max=").append(call(ca, "getGroupMaxVolume", ZONE, g))
                            .append(" usages=").append(u);
                } catch (Throwable t) {
                    out.append("\nLISTERR group ").append(g).append(' ').append(cause(t));
                }
            }
        } catch (Throwable t) {
            out.append("\nLISTERR groups ").append(cause(t));
        }
        try {
            Object cac = audioControl(cl, iCar);
            int n = Math.min(call(cac, "getCount"), 64);
            for (int c = 0; c < n; c++) {
                try {
                    int type = call(cac, "getType", c);
                    // 2 - float: целое значение у него не читается.
                    if (type == 2) continue;
                    int[] r = (int[]) cac.getClass().getMethod("getIntegerValueRange", int.class).invoke(cac, c);
                    Object name = cac.getClass().getMethod("getName", int.class).invoke(cac, c);
                    out.append("\nCTRL id=").append(c)
                            .append(" cur=").append(call(cac, "getIntegerValue", c))
                            .append(" min=").append(r != null && r.length > 0 ? r[0] : 0)
                            .append(" max=").append(r != null && r.length > 1 ? r[1] : (type == CONTROL_TYPE_BOOL ? 1 : 0))
                            .append(" type=").append(type)
                            .append(" flags=").append(call(cac, "getFlags", c))
                            .append(" name=").append(String.valueOf(name).trim().replaceAll("\\s+", "_"));
                } catch (Throwable t) {
                    out.append("\nLISTERR control ").append(c).append(' ').append(cause(t));
                }
            }
        } catch (Throwable t) {
            out.append("\nLISTERR controls ").append(cause(t));
        }
        System.out.println(out);
    }

    private static final String USAGE = "usage: chime get|0|1|2 | notify get|0..100"
            + " | media get|up|down|mute|step N|0..100 | list"
            + " | alarm|ring|system|safety|vehicle get|0..100 | touch|lock|unlock get|0|1"
            + " | usage N get|0..100 | group ID get|0..100";

    public static void main(String[] args) {
        try {
            boolean listing = args != null && args.length > 0 && "list".equals(args[0]);
            if (!listing && (args == null || args.length < 2)) {
                System.out.println("AUDIO_FAIL " + USAGE);
                return;
            }
            DexClassLoader cl = new DexClassLoader(CAR_JAR + ":" + ENH_JAR,
                    "/data/local/tmp/evodeck", null, ClassLoader.getSystemClassLoader());
            Object iCar = carService(cl);
            int sound = indexOf(SOUND_KEYS, args[0]);
            int sw = indexOf(SWITCH_KEYS, args[0]);
            boolean byUsage = "usage".equals(args[0]);
            if (listing) list(cl, iCar);
            else if (byUsage || "group".equals(args[0])) {
                if (args.length < 3) System.out.println("AUDIO_FAIL " + USAGE);
                else diagnose(cl, iCar, byUsage, args[1], args[2]);
            }
            else if (sound >= 0) soundVol(cl, iCar, SOUND_KEYS[sound], SOUND_USAGES[sound], args[1]);
            else if (sw >= 0) soundSwitch(cl, iCar, SWITCH_KEYS[sw], SWITCH_INDEXES[sw], args[1]);
            else if ("chime".equals(args[0])) chime(cl, iCar, args[1]);
            else if ("notify".equals(args[0])) notifyVol(cl, iCar, args[1]);
            else if ("media".equals(args[0])) mediaVol(cl, iCar, args[1], args.length > 2 ? args[2] : null);
            else System.out.println("AUDIO_FAIL " + USAGE);
        } catch (Throwable t) {
            Throwable c = t;
            while (c.getCause() != null && c.getCause() != c) c = c.getCause();
            System.out.println("AUDIO_FAIL " + c);
        }
    }
}
