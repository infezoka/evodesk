import android.content.ComponentName;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * EvoKeys — кнопки руля (docs/WHEEL-KEYS.md §9–10).
 *
 * Долгоживущий помощник на app_process: uid 1000 в домене SELinux shell (запуск
 * `runcon u:r:shell:s0 ... app_process ... EvoKeys run` из evo-keys-apply.sh, setuid здесь).
 * Под su колбэки не доходят: system_server -> su binder call = avc denied.
 *
 * Путь: IActivityManager.peekService(com.core.system.service/.CoreSystemServer)
 * -> ICoreSystemServer.getService("input_policy") -> ts.car.input.IHardKeyPolicyManager.
 * Сцены:
 *  - 507 scene_key_test (приоритет 20, политика 3 «обработать и передать дальше») — монитор
 *    всех кнопок, штатное действие сохраняется;
 *  - 525 scene_wd_hw_h5 (приоритет 12 > медиасцен 11, политика 2) — «забор» 85/87/88 и их
 *    _LONG: штатное переключение трека не выполняется, действие делает EvoDeck.
 *
 * Голос 231 (docs/WHEEL-KEYS.md §12) сценой не забрать: у 517/508/521 один приоритет, событие получают все.
 *  - Sera (com.huawei.voice.car, сцена 517) — токен `nosera`: убираем сцену 517 из маршрута кнопки
 *    ({@link #detachSera}); процесс Sera, её wake-word и регистрация не тронуты. Вернуть сцену может только
 *    новая регистрация (перезапуск Sera или ГУ) — это делает evo-keys-apply.sh off, а пока сцена снята,
 *    неназначенное нажатие отдаём Sera сами ({@link #startSera});
 *  - настройки Bluetooth на удержание (com.seres.phonelinkadapter, сцена 508, таймер 2 с) — до срока вводим
 *    UP ({@link #VOICE_UP_MS}); настоящий UP input_policy отбросит сам («up without down»).
 *
 * Файлы в /data/local/tmp/evodeck-keys (формат совместим с прежним агентом evo-keys.js):
 *  enabled       — "on": работать; иное — снять колбэки и выйти;
 *  active        — токены `87` / `87:S` / `87:L`, `nosera`, `bcast` (пишет WheelAgentSync);
 *  voice         — кто отвечает на 231 (пишем мы, читает диагностика);
 *  agent.pid     — pid помощника (удаляется при штатном выходе);
 *  agent.version — EVO_KEYS_AGENT_VERSION=...;
 *  agent.log     — журнал (`installed pid=`, `key=<код> ...`, `other key=<код>`).
 * Доставка: broadcast com.evolute.evodeck.action.WHEEL_GESTURE (extra line) от uid 1000.
 */
public final class EvoKeys {
    static final String VERSION = "EVO_KEYS_AGENT_VERSION=j6";
    static final String DIR = "/data/local/tmp/evodeck-keys";
    static final String PKG = "com.evolute.evodeck";
    static final String ACTION = "com.evolute.evodeck.action.WHEEL_GESTURE";
    static final String POLICY = "ts.car.input.IHardKeyPolicyManager";
    static final String CB = "ts.car.input.IKeyEventCallback";
    static final String CORE = "com.core.lib.common.ICoreSystemServer";
    static final String CORE_COMPONENT = "com.core.system.service/.CoreSystemServer";

    static final int TX_ADD_KEY = 1, TX_REMOVE_KEY = 2, TX_ADD_LONG = 4, TX_REMOVE_LONG = 5, TX_PROCESS = 8;
    static final int SCENE_MONITOR = 507;
    static final int SCENE_CAPTURE = 525;
    /** Коды, которые сцена 525 забирает у медиасцен (keycode-ui.xml). */
    static final Set<Integer> CAPTURABLE = new HashSet<>(java.util.Arrays.asList(85, 87, 88));
    static final long LONG_MS = 700;
    static final int KEY_VOICE = 231;
    /** SCENE_VOICE: единственный слушатель — Sera, единственная кнопка — 231 (keycode-ui.xml). */
    static final int SCENE_SERA = 517;
    static final String SERA = "com.huawei.voice.car";
    /** Токен active: Sera на 231 не отвечает, действие делает EvoDeck. */
    static final String TOKEN_NOSERA = "nosera";
    /** Срок UP для 231: PhoneLinkAdapter открывает настройки Bluetooth через 2000 мс удержания. */
    static final long VOICE_UP_MS = 1500;
    /** Штатный порог долгого нажатия 231 (телефон не подключён). */
    static final long STOCK_LONG_MS = 2000;
    static final long LOG_MAX = 256 * 1024;
    /** Подряд пустых/нечитаемых `enabled` до выхода (~30 с при поллинге 1 с). */
    static final int EMPTY_ENABLED_MAX = 30;

    static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    static final Object lock = new Object();

    static volatile IBinder policy;
    static volatile boolean policyDead;
    static final Cb monitorCb = new Cb(SCENE_MONITOR);
    static final Cb captureCb = new Cb(SCENE_CAPTURE);
    static volatile boolean monitorOn;
    static volatile boolean captureOn;
    /** Токены active: код -> 'F' (всё), 'S' (одно/двойное), 'L' (долгое). */
    static volatile Map<Integer, Character> tokens = new HashMap<>();
    static volatile boolean evodeckAlive = true;
    static volatile boolean wantSeraOff;
    static long seq;

    // ---------------------------------------------------------------- main

    public static void main(String[] args) {
        String cmd = args.length > 0 ? args[0] : "";
        if (!"run".equals(cmd)) {
            System.out.println("usage: EvoKeys run");
            System.exit(2);
        }
        int uid0 = android.os.Process.myUid();
        try {
            if (uid0 == 0) {
                android.system.Os.setgid(1000);
                android.system.Os.setuid(1000);
            }
        } catch (Throwable t) {
            log("setuid error " + t);
        }
        int pid = android.os.Process.myPid();
        write(DIR + "/agent.version", VERSION + "\n");
        write(DIR + "/agent.pid", pid + "\n");
        log("start pid=" + pid + " uid=" + uid0 + "->" + android.os.Process.myUid() + " ctx=" + ctx());
        int rc = 0;
        seraWorker.scheduleWithFixedDelay(EvoKeys::seraTick, 1, 1, TimeUnit.SECONDS);
        try {
            loop(pid);
        } catch (Throwable t) {
            log("fatal " + t);
            rc = 1;
        } finally {
            synchronized (lock) {
                unregisterAll();
            }
            String marker = read(DIR + "/agent.pid").trim();
            if (marker.equals(String.valueOf(pid))) new File(DIR + "/agent.pid").delete();
            log("stopped pid=" + pid);
        }
        System.exit(rc);
    }

    static void loop(int pid) throws Exception {
        long nextAlive = 0;
        String lastActive = null;
        boolean installedLogged = false;
        int emptyEnabled = 0;
        while (true) {
            if (!new File(DIR).isDirectory()) {
                log(DIR + " missing, exit");
                return;
            }
            String en = read(DIR + "/enabled").trim();
            if (en.isEmpty()) {
                // Пусто/не читается: не выходим сразу (запись могла не успеть), но и не висим вечно.
                if (++emptyEnabled >= EMPTY_ENABLED_MAX) {
                    log("enabled empty/unreadable " + emptyEnabled + " polls, exit");
                    return;
                }
            } else if (!"on".equals(en)) {
                log("enabled=" + en + ", exit");
                return;
            } else {
                emptyEnabled = 0;
            }
            String marker = read(DIR + "/agent.pid").trim();
            if (!marker.isEmpty() && !marker.equals(String.valueOf(pid))) {
                log("agent.pid=" + marker + " is not me, exit");
                return;
            }
            String active = read(DIR + "/active");
            if (!active.equals(lastActive)) {
                tokens = parseTokens(active);
                wantSeraOff = hasToken(active, TOKEN_NOSERA);
                lastActive = active;
                log("active [" + active.trim() + "]");
            }
            long now = SystemClock.uptimeMillis();
            if (now >= nextAlive) {
                evodeckAlive = processRunning(PKG);
                nextAlive = now + 2000;
            }
            synchronized (lock) {
                if (policy == null || policyDead || !policy.isBinderAlive()) {
                    if (policy != null) log("input_policy died, reconnect");
                    monitorOn = false;
                    captureOn = false;
                    policy = null;
                    policyDead = false;
                    IBinder p = connect();
                    if (p != null) {
                        policy = p;
                        try {
                            p.linkToDeath(() -> policyDead = true, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                if (policy != null) {
                    if (!monitorOn) monitorOn = register(monitorCb, true);
                    boolean wantCapture = evodeckAlive && wantsCapture(tokens);
                    if (wantCapture && !captureOn) {
                        captureOn = register(captureCb, true);
                        if (captureOn) log("capture on: 85/87/88 -> EvoDeck (scene " + SCENE_CAPTURE + ")");
                    } else if (!wantCapture && captureOn) {
                        register(captureCb, false);
                        captureOn = false;
                        log("capture off (" + (evodeckAlive ? "no capturable in active" : "EvoDeck not running") + ")");
                    }
                    if (monitorOn && !installedLogged) {
                        log("installed pid=" + pid + " " + VERSION + " scenes=" + SCENE_MONITOR
                            + (captureOn ? "+" + SCENE_CAPTURE : "") + " bcast=on");
                        installedLogged = true;
                    }
                }
            }
            Thread.sleep(policy == null ? 3000 : 1000);
        }
    }

    // ---------------------------------------------------------------- binder

    static IBinder connect() {
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            Method peek = am.getClass().getMethod("peekService", Intent.class, String.class, String.class);
            Intent it = new Intent().setComponent(ComponentName.unflattenFromString(CORE_COMPONENT));
            IBinder core = (IBinder) peek.invoke(am, it, null, "android");
            if (core == null) {
                log("CoreSystemServer not bound yet");
                return null;
            }
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(CORE);
                d.writeString("input_policy");
                core.transact(2, d, r, 0);
                r.readException();
                IBinder pol = r.readStrongBinder();
                if (pol == null) log("input_policy = null");
                return pol;
            } finally {
                d.recycle();
                r.recycle();
            }
        } catch (Throwable t) {
            log("connect error " + root(t));
            return null;
        }
    }

    /** Добавить/снять колбэки кнопок и долгого нажатия сцены cb.scene. */
    static boolean register(Cb cb, boolean add) {
        IBinder p = policy;
        if (p == null) return false;
        boolean a = call(p, add ? TX_ADD_KEY : TX_REMOVE_KEY, cb, cb.scene);
        boolean b = call(p, add ? TX_ADD_LONG : TX_REMOVE_LONG, cb, cb.scene);
        return a && b;
    }

    static void unregisterAll() {
        if (policy == null) return;
        if (captureOn) register(captureCb, false);
        if (monitorOn) register(monitorCb, false);
        captureOn = false;
        monitorOn = false;
    }

    static boolean call(IBinder b, int code, IBinder cb, int scene) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(POLICY);
            d.writeStrongBinder(cb);
            d.writeInt(scene);
            b.transact(code, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) {
            log("txn " + code + " scene=" + scene + " error " + root(t));
            return false;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    /** processHardKeyFromPolicy(KeyEvent, display) — отдать кнопку штатной цепочке. */
    static void inject(IBinder b, KeyEvent ev, int display) {
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(POLICY);
            d.writeInt(1);
            ev.writeToParcel(d, 0);
            d.writeInt(display);
            b.transact(TX_PROCESS, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            log("inject error " + root(t));
        } finally {
            d.recycle();
        }
    }

    /** ts.car.input.IKeyEventCallback: 1 onKeyEvent(KeyEvent, scene, display), 2 onKeyLongPress. */
    static final class Cb extends Binder {
        final int scene;

        Cb(int scene) {
            this.scene = scene;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == 1 || code == 2) {
                try {
                    data.enforceInterface(CB);
                    KeyEvent ev = data.readInt() != 0 ? KeyEvent.CREATOR.createFromParcel(data) : null;
                    int a = data.readInt();
                    int b = data.readInt();
                    if (ev != null) {
                        final boolean isLong = code == 2;
                        worker.execute(() -> onEvent(scene, isLong, ev, a, b));
                    }
                } catch (Throwable t) {
                    log("cb error " + t);
                }
                if (reply != null) reply.writeNoException();
                return true;
            }
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    // ---------------------------------------------------------------- gestures (worker thread)

    static final class Press {
        long downTime = -1;
        boolean longFired;
        ScheduledFuture<?> timer;
    }

    static final Map<Integer, Press> presses = new HashMap<>();
    static final ArrayDeque<String> recent = new ArrayDeque<>();
    static final Map<Integer, Integer> otherCount = new HashMap<>();
    static int rawLogged;

    static void onEvent(int scene, boolean isLong, KeyEvent ev, int a, int display) {
        int code = ev.getKeyCode();
        int act = ev.getAction();
        if (rawLogged < 300) {
            rawLogged++;
            log("ev scene=" + scene + (isLong ? " LONGPRESS" : "") + " key=" + code + " act=" + act
                + " rep=" + ev.getRepeatCount() + " down=" + ev.getDownTime() + " t=" + ev.getEventTime()
                + " a=" + a + " d=" + display);
        }
        // Одно и то же событие приходит в 507 и в 525 — обрабатываем один раз.
        String id = code + "/" + act + "/" + ev.getRepeatCount() + "/" + ev.getDownTime() + "/" + ev.getEventTime() + "/" + isLong;
        if (recent.contains(id)) return;
        recent.addLast(id);
        while (recent.size() > 32) recent.removeFirst();

        boolean voice = code == KEY_VOICE;
        // Нажатие уже закрыто нашим UP: настоящий input_policy отбрасывает, но не полагаемся на это.
        if (voice && act == KeyEvent.ACTION_UP && !isLong && ev.getDownTime() == voiceDone) return;
        boolean capturable = CAPTURABLE.contains(code);
        Character tok = tokens.get(code);
        // cap = сцена 525 реально забрала кнопку (код в CAPTURABLE и есть токен в active).
        // Для 231 то же значит «Sera не отвечает».
        boolean cap = (captureOn && capturable || voice && seraSilent()) && tok != null;
        boolean sendShort = tok != null && (tok == 'F' || tok == 'S');
        boolean sendLong = tok != null && (tok == 'F' || tok == 'L');
        if (!sendShort && !sendLong) {
            if (captureOn && capturable) {
                // Сцена 525 уже перехватила кнопку, но в active её нет — вернуть штатно.
                if (act == KeyEvent.ACTION_UP || isLong) passthrough(ev, display);
                return;
            }
            if (act == KeyEvent.ACTION_UP || isLong) {
                Integer n = otherCount.get(code);
                int c = n == null ? 0 : n;
                if (c < 200) log("other key=" + code + " display=" + display + (isLong ? " long" : ""));
                otherCount.put(code, c + 1);
                // Штатно Sera отвечает только на короткое (< 2 с): дольше input_policy отдаёт кнопку сценам *_LONG.
                if (voice && !isLong && ev.getEventTime() - ev.getDownTime() < STOCK_LONG_MS) seraInstead("not assigned");
            }
            return;
        }
        Press st = presses.get(code);
        if (st == null) {
            st = new Press();
            presses.put(code, st);
        }
        final Press press = st;
        String mode = cap ? "cap" : "monitor";
        if (isLong) {
            cancel(press);
            if (press.longFired && press.downTime == ev.getDownTime()) return;
            press.downTime = ev.getDownTime();
            press.longFired = true;
            if (sendLong) gesture(code, "LONG", ev.getEventTime(), cap, "longpress " + mode, ev, display);
            else if (captureOn && capturable) passthrough(ev, display);
            return;
        }
        if (act == KeyEvent.ACTION_DOWN) {
            if (ev.getRepeatCount() > 0 && press.downTime == ev.getDownTime()) return;
            cancel(press);
            press.downTime = ev.getDownTime();
            press.longFired = false;
            if (voice) armVoiceUp(press, ev, display);
            if (sendLong) {
                final long dt = ev.getDownTime();
                final boolean c2 = cap;
                press.timer = worker.schedule(() -> {
                    if (press.downTime != dt || press.longFired) return;
                    press.longFired = true;
                    press.timer = null;
                    gesture(code, "LONG", SystemClock.uptimeMillis(), c2, "held " + LONG_MS + "ms " + (c2 ? "cap" : "monitor"), ev, display);
                }, LONG_MS, TimeUnit.MILLISECONDS);
            }
            return;
        }
        if (act != KeyEvent.ACTION_UP) return;
        cancel(press);
        if (voice) {
            voiceDone = ev.getDownTime();
            cancelVoiceUp();
        }
        long held = Math.max(0, ev.getEventTime() - ev.getDownTime());
        if (press.longFired && press.downTime == ev.getDownTime()) {
            log("key=" + code + " LONG released held=" + held + "ms");
        } else if (held >= LONG_MS && sendLong) {
            gesture(code, "LONG", ev.getEventTime(), cap, "held=" + held + "ms " + mode, ev, display);
        } else if (held < LONG_MS && sendShort) {
            gesture(code, "SINGLE", ev.getEventTime(), cap, "held=" + held + "ms " + mode, ev, display);
        } else if (captureOn && capturable) {
            // Жест не назначен, а кнопка была захвачена сценой 525 — отдаём штатно.
            passthrough(ev, display);
        } else if (voice && seraState == SERA_OFF) {
            if (held < LONG_MS) seraInstead("short not assigned");
            else log("key=" + code + " held=" + held + "ms -> nothing (long not assigned)");
        } else {
            log("key=" + code + " held=" + held + "ms " + mode + " -> stock only");
        }
        press.downTime = -1;
        press.longFired = false;
    }

    static void cancel(Press p) {
        if (p.timer != null) {
            p.timer.cancel(false);
            p.timer = null;
        }
    }

    static void gesture(int code, String g, long eventTime, boolean cap, String note, KeyEvent ev, int display) {
        // Без EvoDeck broadcast «проходит» в пустоту, а Sera с кнопки снята — отдаём нажатие ей.
        if (code == KEY_VOICE && !evodeckAlive && seraState == SERA_OFF) {
            if ("SINGLE".equals(g)) seraInstead("EvoDeck not running");
            return;
        }
        long s = ++seq;
        String line = "GESTURE " + code + " " + g + " " + eventTime + " " + s + (cap ? " cap" : "");
        String err = broadcast(line);
        if (err == null) {
            log("key=" + code + " " + g + " " + note + " -> bcast");
            return;
        }
        log("send error: " + err);
        if (code == KEY_VOICE) {
            if ("SINGLE".equals(g)) seraInstead("no listener");
        } else if (cap && "SINGLE".equals(g)) {
            log("key=" + code + " -> stock (no listener)");
            passthrough(ev, display);
        }
    }

    /** Отдать забранную кнопку штатно: снять сцену 525, DOWN+UP в политику, вернуть сцену. */
    static void passthrough(KeyEvent ev, int display) {
        synchronized (lock) {
            IBinder p = policy;
            if (p == null) return;
            boolean was = captureOn;
            if (was) {
                register(captureCb, false);
                captureOn = false;
            }
            long now = SystemClock.uptimeMillis();
            inject(p, new KeyEvent(now, now, KeyEvent.ACTION_DOWN, ev.getKeyCode(), 0), display);
            inject(p, new KeyEvent(now, now + 80, KeyEvent.ACTION_UP, ev.getKeyCode(), 0), display);
            // Повторная регистрация — главный цикл (через ~1 с), если EvoDeck жив.
        }
    }

    // ---------------------------------------------------------------- voice 231

    /** Состояние сцены 517 на кнопке 231. */
    static final int SERA_UNKNOWN = 0, SERA_ON = 1, SERA_OFF = 2, SERA_ABSENT = 3;
    static final String[] SERA_NAMES = {"unknown", "on", "off", "absent"};
    /** Паузы между проверками, с: Sera регистрирует сцену не сразу после старта процесса. */
    static final int[] SERA_BACKOFF_S = {2, 3, 5, 10, 20, 30, 300};

    /** Всё ниже — только поток seraWorker (кроме volatile). */
    static final ScheduledExecutorService seraWorker = Executors.newSingleThreadScheduledExecutor();
    static volatile int seraState = SERA_UNKNOWN;
    static int seraPid = -1, seraStep, seraTicks;
    static long seraNext;
    static boolean seraWanted;
    static IBinder seraPolicy;
    static String seraReported = "";

    /** Поток worker: удержание 231. */
    static ScheduledFuture<?> voiceUp;
    static long voiceDone = -1;

    /** Sera на 231 не ответит: сцена снята или не зарегистрирована. */
    static boolean seraSilent() {
        return seraState == SERA_OFF || seraState == SERA_ABSENT;
    }

    static void seraTick() {
        try {
            IBinder p = policy;
            if (p == null || !monitorOn) {
                seraState = SERA_UNKNOWN;
                seraPolicy = null;
                return;
            }
            boolean want = wantSeraOff && evodeckAlive;
            if (seraTicks++ % 2 == 0) {
                int pid = processPid(SERA);
                if (pid != seraPid) {
                    // Новый процесс зарегистрируется заново, и Sera снова на кнопке.
                    seraPid = pid;
                    seraState = SERA_UNKNOWN;
                    seraNext = 0;
                    seraStep = 0;
                }
            }
            if (want != seraWanted || p != seraPolicy) {
                seraWanted = want;
                seraPolicy = p;
                seraNext = 0;
                seraStep = 0;
            }
            long now = SystemClock.uptimeMillis();
            if (now < seraNext) return;
            String how = "dump";
            int st = parseSera(dumpCore());
            if (want && (st == SERA_ON || st == SERA_UNKNOWN)) {
                int r = detachSera(p);
                if (st == SERA_ON) {
                    st = parseSera(dumpCore());
                } else {
                    // Маршрут не прочитать: верим ответу input_policy.
                    how = "txn";
                    st = r > 0 ? SERA_OFF : r == 0 ? SERA_ABSENT : SERA_UNKNOWN;
                }
            }
            seraState = st;
            seraNext = SystemClock.uptimeMillis() + SERA_BACKOFF_S[seraStep] * 1000L;
            if (seraStep < SERA_BACKOFF_S.length - 1) seraStep++;
            String s = "sera=" + SERA_NAMES[st] + " want=" + (want ? "off" : "on") + " pid=" + seraPid + " by=" + how;
            if (!s.equals(seraReported)) {
                seraReported = s;
                log("voice " + s);
                write(DIR + "/voice", s + "\n");
                broadcast("VOICE " + s);
            }
        } catch (Throwable t) {
            log("voice error " + root(t));
        }
    }

    /**
     * Убрать сцену 517 из маршрута 231. removeKeyEventCallBack(наш колбэк, 517) в прошивке F515 удаляет сцену из
     * карты кнопок, не сверяя владельца; регистрация Sera остаётся за ней (binder другой).
     *
     * @return 1 — принято, 0 — сцена не зарегистрирована, -1 — ошибка
     */
    static int detachSera(IBinder p) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(POLICY);
            d.writeStrongBinder(monitorCb);
            d.writeInt(SCENE_SERA);
            p.transact(TX_REMOVE_KEY, d, r, 0);
            r.readException();
            return 1;
        } catch (IllegalArgumentException e) {
            return 0;
        } catch (Throwable t) {
            log("detach sera error " + root(t));
            return -1;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static final Pattern SERA_ROUTE = Pattern.compile("sceneType: " + SCENE_SERA + "\\b");
    private static final Pattern SERA_REGISTERED =
        Pattern.compile("mCallbackList index: \\d+, list\\.sceneType: " + SCENE_SERA + "\\b");

    /** Состояние Sera по dump HardKeyService (тот же разбор — keys_sera в evo-keys-apply.sh). */
    static int parseSera(String dump) {
        String head = "mKeycodeMap.keycode: " + KEY_VOICE;
        boolean seen = false, in = false, on = false;
        for (String raw : dump.split("\n")) {
            String l = raw.trim();
            if (l.startsWith("mKeycodeMap.keycode:")) {
                in = l.equals(head);
                seen |= in;
            } else if (!l.startsWith("mKeycodeMap index:")) {
                in = false;
            } else if (in && SERA_ROUTE.matcher(l).find()) {
                on = true;
            }
        }
        if (!seen) return SERA_UNKNOWN;
        if (on) return SERA_ON;
        return SERA_REGISTERED.matcher(dump).find() ? SERA_OFF : SERA_ABSENT;
    }

    static String dumpCore() {
        return exec(5, "/system/bin/dumpsys", "activity", "service", CORE_COMPONENT);
    }

    /** Нажатие, которое должна была получить Sera, — если она снята с кнопки. */
    static void seraInstead(String why) {
        if (seraState == SERA_OFF) seraWorker.execute(() -> startSera(why));
    }

    /** То же, что делает сама Sera по кнопке (WakeupEvent: mode 7 — «кнопка»); uid 1000 проходит её разрешение. */
    static void startSera(String why) {
        String out = exec(6, "/system/bin/cmd", "activity", "startservice",
            "-a", "com.huawei.ai.wakeup.WAKEUP_RECEIVER", "-p", SERA,
            "--es", "wakeupInfo", "{\"direction\":1,\"stage\":1,\"mode\":7,\"needGreetings\":true}",
            "--es", "recognizeText", "", "--ez", "isNeedClarify", "false");
        log("voice key=" + KEY_VOICE + " -> Sera (" + why + "): " + out.trim().replace('\n', ' '));
    }

    /** Кнопкой владеет EvoDeck: удержание не должно дойти до таймера настроек Bluetooth. */
    static void armVoiceUp(Press press, KeyEvent ev, int display) {
        cancelVoiceUp();
        if (!evodeckAlive) return;
        final long dt = ev.getDownTime();
        long delay = Math.max(0, dt + VOICE_UP_MS - SystemClock.uptimeMillis());
        voiceUp = worker.schedule(() -> {
            voiceUp = null;
            if (press.downTime != dt) return;
            IBinder p = policy;
            if (p == null) return;
            inject(p, new KeyEvent(dt, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KEY_VOICE, 0), display);
            log("voice key=" + KEY_VOICE + " held " + VOICE_UP_MS + "ms -> UP injected (no Bluetooth settings)");
        }, delay, TimeUnit.MILLISECONDS);
    }

    static void cancelVoiceUp() {
        if (voiceUp != null) {
            voiceUp.cancel(false);
            voiceUp = null;
        }
    }

    /** Вывод команды; не дольше [sec] с (cmd на F515 может зависнуть). */
    static String exec(int sec, String... cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            final Process run = p;
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[8192];
                try {
                    java.io.InputStream in = run.getInputStream();
                    for (int n; (n = in.read(buf)) > 0; ) {
                        synchronized (out) {
                            out.write(buf, 0, n);
                        }
                    }
                } catch (Throwable ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            reader.join(sec * 1000L);
            boolean hung = reader.isAlive();
            synchronized (out) {
                return hung ? "timeout" : new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (Throwable t) {
            return "error " + root(t);
        } finally {
            if (p != null) p.destroy();
        }
    }

    // ---------------------------------------------------------------- delivery

    static Method broadcastMethod;
    static Object amService;

    /** null — отправлено; иначе текст ошибки. */
    static synchronized String broadcast(String line) {
        try {
            if (amService == null) {
                amService = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
                for (Method m : amService.getClass().getMethods()) {
                    if (m.getName().equals("broadcastIntentWithFeature")) {
                        broadcastMethod = m;
                        break;
                    }
                }
                if (broadcastMethod == null) {
                    for (Method m : amService.getClass().getMethods()) {
                        if (m.getName().equals("broadcastIntent")) {
                            broadcastMethod = m;
                            break;
                        }
                    }
                }
                if (broadcastMethod == null) return "no broadcastIntent";
            }
            Intent it = new Intent(ACTION).setPackage(PKG).putExtra("line", line)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            Class<?>[] types = broadcastMethod.getParameterTypes();
            Object[] args = new Object[types.length];
            int lastInt = -1;
            for (int i = 0; i < types.length; i++) if (types[i] == int.class) lastInt = i;
            for (int i = 0; i < types.length; i++) {
                Class<?> t = types[i];
                if (t == Intent.class) args[i] = it;
                else if (t == int.class) args[i] = i == lastInt ? -2 /* USER_CURRENT */ : -1;
                else if (t == boolean.class) args[i] = false;
                else args[i] = null;
            }
            Object res = broadcastMethod.invoke(amService, args);
            if (res instanceof Integer && (Integer) res < 0) return "broadcast rc=" + res;
            return null;
        } catch (Throwable t) {
            amService = null;
            broadcastMethod = null;
            return String.valueOf(root(t));
        }
    }

    /** Жив ли процесс пакета (IActivityManager.getRunningAppProcesses, uid 1000 видит все). */
    static boolean processRunning(String name) {
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            List<?> list = (List<?>) am.getClass().getMethod("getRunningAppProcesses").invoke(am);
            if (list == null) return true;
            for (Object o : list) {
                String pn = (String) o.getClass().getField("processName").get(o);
                if (name.equals(pn)) return true;
            }
            return false;
        } catch (Throwable t) {
            return true; // не знаем — не отключаем забор
        }
    }

    /** pid процесса [name]; 0 — нет или не узнать. */
    static int processPid(String name) {
        try {
            Object am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
            List<?> list = (List<?>) am.getClass().getMethod("getRunningAppProcesses").invoke(am);
            if (list != null) {
                for (Object o : list) {
                    if (name.equals(o.getClass().getField("processName").get(o))) return o.getClass().getField("pid").getInt(o);
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    // ---------------------------------------------------------------- helpers

    static boolean hasToken(String text, String token) {
        return java.util.Arrays.asList(text.trim().split("\\s+")).contains(token);
    }

    /** `87 24:L 502:S bcast` -> {87:F, 24:L, 502:S}. */
    static Map<Integer, Character> parseTokens(String text) {
        Map<Integer, Character> out = new HashMap<>();
        for (String raw : text.trim().split("\\s+")) {
            if (raw.isEmpty()) continue;
            String num = raw;
            char kind = 'F';
            int i = raw.indexOf(':');
            if (i > 0) {
                num = raw.substring(0, i);
                String k = raw.substring(i + 1);
                if (k.equals("S")) kind = 'S';
                else if (k.equals("L")) kind = 'L';
                else continue;
            }
            try {
                int c = Integer.parseInt(num);
                if (c > 0 && c < 100000) out.put(c, kind);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    static boolean wantsCapture(Map<Integer, Character> t) {
        for (Integer c : CAPTURABLE) if (t.containsKey(c)) return true;
        return false;
    }

    static String ctx() {
        return read("/proc/self/attr/current").trim();
    }

    static Throwable root(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t;
    }

    /** Последняя ошибка чтения по пути: поллинг повторяет её, в лог — только при смене текста. */
    private static final Map<String, String> lastReadErr = new HashMap<>();

    static String read(String path) {
        FileInputStream in;
        try {
            in = new FileInputStream(path);
        } catch (Throwable t) {
            noteReadErr(path, String.valueOf(root(t)));
            return "";
        }
        // Файл открылся — прежняя ошибка этого пути больше не актуальна (даже если он пуст).
        synchronized (lastReadErr) {
            lastReadErr.remove(path);
        }
        try {
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            noteReadErr(path, String.valueOf(root(t)));
            return "";
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void noteReadErr(String path, String err) {
        synchronized (lastReadErr) {
            if (err.equals(lastReadErr.get(path))) return;
            lastReadErr.put(path, err);
        }
        log("read error " + path + ": " + err);
    }

    static void write(String path, String text) {
        try (FileOutputStream out = new FileOutputStream(path)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            log("write error " + path + ": " + root(t));
        }
    }

    static synchronized void log(String s) {
        String line = (System.currentTimeMillis() / 1000) + " " + s + "\n";
        System.out.print(line);
        System.out.flush();
        try {
            File f = new File(DIR + "/agent.log");
            if (f.length() > LOG_MAX) {
                // Оставить хвост ~64 КиБ (на месте, тот же inode).
                try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
                    long len = raf.length();
                    byte[] tail = new byte[64 * 1024];
                    raf.seek(len - tail.length);
                    raf.readFully(tail);
                    raf.setLength(0);
                    raf.seek(0);
                    raf.write(tail);
                }
            }
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }
}
