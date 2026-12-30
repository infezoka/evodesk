import android.os.Binder;
import android.os.IBinder;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.io.RandomAccessFile;

/**
 * EvoHvacDaemon - persistent CarProperty writer for the climate card.
 *
 * Why: a one-shot `app_process EvoCar ...` costs 0.5-1 s (process start, dex load,
 * CarService lookup), and a key press needs set 1 -> hold -> set 0, so the app had
 * to keep its own 1 s pause and rejected a second tap while the first was running.
 * This daemon starts once, keeps the ICarProperty interface and a FIFO open, and
 * performs the hold itself.
 *
 * Run (started by the app through local adb):
 *   CLASSPATH=/data/local/tmp/evodeck/agents/evo.dex \
 *     setsid app_process /system/bin EvoHvacDaemon
 *
 * FIFO: /data/local/tmp/evodeck/hvac.fifo, one command per line:
 *   s <id> <area> <int|float|bool> <value>   direct write
 *   p <id> <hold_ms>                         press: set 1, sleep, set 0
 *   g                                        read fan level (UI 1..9)
 *   q                                        exit
 *
 * Learned commands (TCP after AUTH only, never FIFO). On a firmware whose property
 * numbers differ the app finds a command by name and verifies it on this very car.
 * ALLOWED stays as is; these lines have their own table LEARN and their own checks:
 *   b <action> <id>            bind: known action, right type, access=2, id not taken
 *   l <action> <id> <value>    send: only the bound id, only a value from the table
 *   w <action> <id> <readId> <before> <back> [<downId>]   arm the return: if this
 *                              connection breaks or is silent for 6 s, the daemon
 *                              puts the function back; "w -" disarms
 *   n                          keep-alive
 *
 * TCP: 127.0.0.1:47654, same line protocol, one reply per line:
 *   OK <ms>   command executed
 *   FAN <n>   reply to g (n = -1 when unknown)
 *   ERR ...   failure
 * The app keeps one socket open and sends a line per tap: a command costs
 * microseconds instead of an adb shell round trip (~0.3 s).
 *
 * Output/errors: /data/local/tmp/evodeck/hvacd.log (append, rotated at ~64 KiB).
 * Fan status for the next direction is published to
 * /data/local/tmp/evodeck/hvacd.state as `fan=<level>` (UI level, raw + 1).
 *
 * Keep this file ASCII-only (build-native javac may default to cp1251).
 */
public final class EvoHvacDaemon {

    private static final String DIR = "/data/local/tmp/evodeck";
    private static final String FIFO = DIR + "/hvac.fifo";
    private static final String LOG = DIR + "/hvacd.log";
    private static final String STATE = DIR + "/hvacd.state";
    private static final String TOKEN_FILE = DIR + "/hvac.token";
    private static final String PID_FILE = DIR + "/hvacd.pid";
    private static final String VERSION_FILE = DIR + "/hvacd.version";
    /** Версия протокола/поведения демона; клиент перезапускает старый. */
    private static final int DAEMON_VERSION = 9;
    private static final long LOG_MAX = 64L * 1024L;

    /** Must match HvacDaemonClient.PORT in the app. */
    private static final int PORT = 47654;

    /** Shared secret for TCP clients: any local app could otherwise write CarProperty. */
    private static volatile String token = "";

    /** Serializes CarProperty writes between the FIFO reader and TCP clients. */
    private static final Object EXEC = new Object();

    /** Fan status property: car reports raw 0..8, the UI level is raw + 1. */
    private static final int FAN_STATUS = 0x214004ad;
    private static final int AUTO_STATUS = 0x214004b9;
    private static final int FAN_UP = 0x2140035c;
    private static final int FAN_DOWN = 0x2140035d;
    private static final int FAN_RAW_MAX = 8;

    /**
     * IDs the daemon may write. The TCP channel is local-only but not trusted:
     * without this list any app could write arbitrary vendor CarProperty. Keep it
     * in sync with ClimateControl and scenario/FeatureCatalog (seats, windows, roof).
     */
    private static final int[] ALLOWED = {
            0x21600285, // ID_HVAC_TEMP_FL
            0x21600284, // ID_HVAC_TEMP_FR
            0x21400366, // обдув стекла (int 1/0)
            0x2140035b, // AUTO (press)
            0x21400359, // A/C (press)
            0x21400362, // режим обдува (press)
            0x21400363, // обогрев заднего стекла/зеркал (press)
            0x21400364, // питание климата (press)
            0x21400367, // забор воздуха (press)
            0x2140035c, // вентилятор вверх (press)
            0x2140035d, // вентилятор вниз (press)
            0x2140028d, 0x2140028e, 0x2140028f, 0x21400290, // сиденья FL/FR
            0x214002b4, 0x214002b5, 0x214002b6, 0x214002b7, // сиденья RL/RR
            0x214002c1, // обогрев руля (1..3, 4 — выкл)
            0x21400291, // люк
            0x21400289, 0x2140028a, 0x2140028b, 0x2140028c, // окна
            0x21400340, // IVI_UNLOCK_SW (отпереть двери, press)
            0x21400341  // IVI_LOCK_SW (запереть двери, press)
    };

    /** How a learned command acts; mirrors WriteKind in the app. */
    private static final int KEY = 1;
    private static final int LEVEL = 2;
    private static final int MODE = 3;
    private static final int TEMP = 4;

    private static final class Learn {
        final String action;
        final int kind;
        /** Hold for KEY and MODE, ms. */
        final int hold;
        /** Allowed values for LEVEL and MODE. */
        final int[] values;

        Learn(String action, int kind, int hold, int... values) {
            this.action = action;
            this.kind = kind;
            this.hold = hold;
            this.values = values;
        }
    }

    /**
     * Actions that may be sent by a learned id; must match WriteAllow in the app. No doors,
     * windows, locks, roof, power, gear, brakes, charging: there is no line for them here.
     */
    private static final Learn[] LEARN = {
            new Learn("seat.heat.fl", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.vent.fl", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.heat.fr", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.vent.fr", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.heat.rl", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.vent.rl", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.heat.rr", LEVEL, 0, 0, 1, 2, 3),
            new Learn("seat.vent.rr", LEVEL, 0, 0, 1, 2, 3),
            new Learn("steering.heat", LEVEL, 0, 1, 2, 3, 4),
            new Learn("climate.power", KEY, 1000),
            new Learn("climate.auto", KEY, 1000),
            new Learn("climate.ac", KEY, 300),
            new Learn("climate.recirc", KEY, 1000),
            new Learn("climate.airflow", MODE, 300, 1, 3, 5),
            new Learn("climate.fan.up", KEY, 300),
            new Learn("climate.fan.down", KEY, 300),
            new Learn("climate.temp", TEMP, 0),
            new Learn("climate.temp_pass", TEMP, 0),
            new Learn("glass.rear_heat", KEY, 1000),
            new Learn("glass.front_defrost", KEY, 1000)
    };

    /** Id bound to LEARN[i] in this run; 0 = none. Guarded by EXEC. */
    private static final int[] BOUND = new int[LEARN.length];

    private static final int GUARD_MS = 6_000;

    /** Return of a function under test: lives with one TCP connection. */
    private static final class Guard {
        Learn what;
        int id;
        int down;
        int readId;
        double before;
        String back;
        /** Something was sent after arming. */
        boolean dirty;
        boolean done;
    }

    /** Armed guard, for the shutdown hook: only one test runs at a time. */
    private static volatile Guard armed;

    private static final Object LOG_LOCK = new Object();

    /** ICarProperty proxy; re-acquired lazily after a failure. */
    private static volatile Object prop = null;

    /** Key currently held at 1, released on shutdown. */
    private static volatile int heldId = 0;

    /** Keep lock objects reachable: GC finalizing them would release the single-instance lock. */
    private static RandomAccessFile lockFile;
    private static FileLock pidLock;

    private static final Object CLIENTS_LOCK = new Object();
    private static int clientCount = 0;
    private static final int MAX_CLIENTS = 16;
    private static final String TOO_LONG = String.valueOf((char) 1) + "TOO_LONG";

    public static void main(String[] args) {
        try {
            log("start pid=" + android.os.Process.myPid());
            ensureDir();
            if (!acquireLock()) {
                log("already running, exit");
                return;
            }
            // Прежний демон мог быть убит (restartForced) посреди permissive-окна: долг его
            // hold (owed) или отложенный deferred гасим, если живых владельцев нет.
            try {
                int swept = EvoSelinuxHold.sweep(SETENFORCE_1);
                if (swept == EvoSelinuxHold.RESTORED) {
                    log("selinux: enforcing restored (stale hold)");
                } else if (swept == EvoSelinuxHold.FAILED) {
                    log("ERR selinux: enforcing NOT restored, debt kept");
                }
            } catch (Throwable ignored) {
            }
            ensureFifo();
            writeText(VERSION_FILE, DAEMON_VERSION + "\n");
            exec("chmod 600 " + VERSION_FILE);
            if (!ensureToken()) {
                log("tcp disabled: token not ready (FIFO only)");
            }
            prop = carProperty();
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                public void run() {
                    releaseHeld();
                    // No EXEC here: exit may have been called by its owner.
                    giveBack(armed, 300);
                }
            }, "release-held"));
            Thread fan = new Thread(new Runnable() {
                public void run() {
                    publishFan(readInt(FAN_STATUS));
                }
            }, "fan-state");
            fan.setDaemon(true);
            fan.start();
            if (!token.isEmpty()) {
                Thread tcp = new Thread(new Runnable() {
                    public void run() {
                        serveTcp();
                    }
                }, "tcp");
                tcp.setDaemon(true);
                tcp.start();
                log("ready fifo=" + FIFO + " tcp=127.0.0.1:" + PORT);
            } else {
                log("ready fifo=" + FIFO + " (no tcp)");
            }
            readLoop();
        } catch (Throwable t) {
            log("FATAL " + rootMsg(t));
            sleep(200);
        }
    }

    /** One client thread per connection; lines are executed under [EXEC]. */
    private static void serveTcp() {
        ServerSocket server = null;
        for (int attempt = 1; attempt <= 4 && server == null; attempt++) {
            try {
                ServerSocket s = new ServerSocket();
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 8);
                server = s;
            } catch (Throwable t) {
                log("ERR tcp bind attempt " + attempt + ": " + rootMsg(t));
                sleep(400);
            }
        }
        if (server == null) {
            log("ERR tcp disabled: port " + PORT + " busy");
            return;
        }
        log("tcp listen port=" + PORT);
        while (!server.isClosed()) {
            final Socket s;
            try {
                s = server.accept();
            } catch (Throwable t) {
                log("ERR tcp accept " + rootMsg(t));
                sleep(100);
                continue;
            }
            boolean start;
            synchronized (CLIENTS_LOCK) {
                start = clientCount < MAX_CLIENTS;
                if (start) clientCount++;
            }
            if (!start) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
                log("ERR tcp too many clients");
                continue;
            }
            try {
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        try {
                            serveClient(s);
                        } finally {
                            synchronized (CLIENTS_LOCK) {
                                clientCount--;
                            }
                        }
                    }
                }, "tcp-client");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                synchronized (CLIENTS_LOCK) {
                    clientCount--;
                }
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
                log("ERR tcp start " + rootMsg(t));
            }
        }
    }

    private static String readLineLimited(java.io.Reader in, int max) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        boolean tooLong = false;
        int c;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c == '\r') continue;
            if (tooLong) continue;
            if (sb.length() >= max) {
                tooLong = true;
                sb.setLength(0);
                continue;
            }
            sb.append((char) c);
        }
        if (!any) return null;
        return tooLong ? TOO_LONG : sb.toString();
    }

    private static void serveClient(Socket s) {
        Guard[] guard = new Guard[1];
        try {
            s.setTcpNoDelay(true);
            // Pre-auth reads must not hang a thread forever.
            s.setSoTimeout(10_000);
            java.io.Reader in = new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            boolean authed = false;
            String line;
            while ((line = readLineLimited(in, 1024)) != null) {
                if (line == TOO_LONG) {
                    reply(out, "ERR too long");
                    break;
                }
                String cmd = line.trim();
                if (cmd.length() == 0) continue;
                if (!authed) {
                    if (cmd.equals("AUTH " + token)) {
                        authed = true;
                        // Постоянный клиент не должен рваться от простоя: после AUTH
                        // снимаем таймаут чтения (до AUTH он защищает от зависаний).
                        s.setSoTimeout(0);
                        reply(out, "OK auth");
                    } else {
                        reply(out, "ERR auth");
                        break;
                    }
                    continue;
                }
                if (isLearned(cmd)) {
                    reply(out, executeLearned(cmd, guard));
                    s.setSoTimeout(guard[0] == null ? 0 : GUARD_MS);
                } else {
                    reply(out, execute(cmd));
                }
            }
        } catch (Throwable t) {
            String m = rootMsg(t);
            if (!m.contains("Socket closed") && !m.contains("Broken pipe") && !m.contains("EOF")
                    && !m.contains("SocketTimeoutException") && !m.contains("timed out")) {
                log("ERR tcp-client " + m);
            }
        } finally {
            if (guard[0] != null) {
                synchronized (EXEC) {
                    giveBack(guard[0], 1500);
                    if (armed == guard[0]) armed = null;
                }
            }
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void reply(OutputStream out, String text) throws Exception {
        out.write((text + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** Executes one line and returns the reply; writes are serialized. */
    private static String execute(String cmd) {
        synchronized (EXEC) {
            long t0 = System.currentTimeMillis();
            try {
                if (cmd.equals("g") || cmd.startsWith("g ")) {
                    // UI level (raw + 1), not the raw 0..8 property: the client compares
                    // it with the 1..9 level from the state file and the card.
                    int raw = readInt(FAN_STATUS);
                    return "FAN " + (raw < 0 ? -1 : Math.min(FAN_RAW_MAX, raw) + 1);
                }
                if (cmd.equals("a") || cmd.startsWith("a ")) {
                    return "AUTO " + readInt(AUTO_STATUS);
                }
                if (cmd.equals("q") || cmd.equals("quit")) {
                    log("quit");
                    System.exit(0);
                }
                handle(cmd);
                return "OK " + (System.currentTimeMillis() - t0);
            } catch (Throwable t) {
                String m = rootMsg(t);
                log("ERR " + cmd + " -> " + m);
                prop = null;
                return "ERR " + m;
            }
        }
    }

    private static boolean isLearned(String cmd) {
        return cmd.equals("n") || cmd.startsWith("b ") || cmd.startsWith("l ") || cmd.startsWith("w ");
    }

    /**
     * Learned lines. A refusal is an answer, not an exception: nothing was sent, and the
     * shared ICarProperty proxy must stay usable.
     */
    private static String executeLearned(String cmd, Guard[] guard) {
        synchronized (EXEC) {
            long t0 = System.currentTimeMillis();
            try {
                String why = learned(cmd.split("\\s+"), guard);
                if (why != null) log("ERR " + cmd + " -> " + why);
                return why != null ? "ERR " + why : "OK " + (System.currentTimeMillis() - t0);
            } catch (Throwable t) {
                String m = rootMsg(t);
                log("ERR " + cmd + " -> " + m);
                return "ERR " + m;
            }
        }
    }

    /** null - done; otherwise the reason of the refusal. */
    private static String learned(String[] a, Guard[] guard) throws Exception {
        if (a[0].equals("n")) return null;
        if (a[0].equals("w") && a.length == 2 && a[1].equals("-")) {
            if (armed == guard[0]) armed = null;
            guard[0] = null;
            return null;
        }
        int i = a.length > 2 ? indexOf(a[1]) : -1;
        if (i < 0) return "action not allowed";
        Learn what = LEARN[i];
        int id = parseId(a[2]);
        if (a[0].equals("b") && a.length == 3) {
            String why = bindRefusal(i, id);
            if (why != null) return why;
            BOUND[i] = id;
            log("bind " + what.action + " id=" + hex(id));
            return null;
        }
        if (BOUND[i] == 0 || BOUND[i] != id) return "not bound: " + what.action + " " + hex(id);
        if (a[0].equals("l") && a.length == 4) {
            if (!accepts(what, a[3])) return "value not allowed: " + a[3];
            Guard g = guard[0];
            // During a test only the function under test may be sent on this connection.
            if (g != null && id != g.id && id != g.down) return "another function is being tested";
            if (g != null) g.dirty = true;
            apply(what, id, a[3]);
            log("l " + what.action + " id=" + hex(id) + " " + a[3] + " ok");
            return null;
        }
        if (a[0].equals("w") && (a.length == 6 || a.length == 7)) {
            if (guard[0] != null || armed != null) return "guard is busy";
            Guard g = new Guard();
            g.what = what;
            g.id = id;
            g.readId = parseId(a[3]);
            g.before = Double.parseDouble(a[4]);
            g.back = a[5];
            g.down = a.length == 7 ? parseId(a[6]) : 0;
            if (!accepts(what, g.back)) return "value not allowed: " + g.back;
            boolean pair = what.action.endsWith(".up");
            if (pair != (g.down != 0) || (pair && g.down != BOUND[indexOf("climate.fan.down")])) return "wrong pair";
            // No reading - no way to put a key back, so no test either.
            if (Double.isNaN(readNumber(g.readId))) return "state is not readable: " + hex(g.readId);
            guard[0] = g;
            armed = g;
            return null;
        }
        return "usage";
    }

    private static int indexOf(String action) {
        for (int i = 0; i < LEARN.length; i++) if (LEARN[i].action.equals(action)) return i;
        return -1;
    }

    /** Type is in bits 16..23 of the id: 0x40 int, 0x60 float; vendor, global area. */
    private static String bindRefusal(int index, int id) throws Exception {
        int head = LEARN[index].kind == TEMP ? 0x2160 : 0x2140;
        if ((id >>> 16) != head) return "wrong type: " + hex(id);
        for (int i = 0; i < BOUND.length; i++) {
            if (i != index && BOUND[i] == id) return hex(id) + " is taken by " + LEARN[i].action;
        }
        Object p = prop();
        Object configs = p.getClass().getMethod("getPropertyList").invoke(p);
        if (!(configs instanceof java.util.List)) return "no property list";
        for (Object cfg : (java.util.List<?>) configs) {
            if (((Integer) cfg.getClass().getMethod("getPropertyId").invoke(cfg)).intValue() != id) continue;
            int access = ((Integer) cfg.getClass().getMethod("getAccess").invoke(cfg)).intValue();
            return access == 2 ? null : "not a command: access=" + access;
        }
        return "no such property: " + hex(id);
    }

    private static boolean accepts(Learn what, String value) {
        try {
            if (what.kind == KEY) return value.equals("press");
            if (what.kind == TEMP) {
                float v = Float.parseFloat(value);
                return v >= 17f && v <= 32f && v * 2f == Math.rint(v * 2f);
            }
            int v = Integer.parseInt(value);
            for (int ok : what.values) if (ok == v) return true;
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void apply(Learn what, int id, String value) throws Exception {
        if (what.kind == KEY) hold(id, "1", what.hold);
        else if (what.kind == MODE) hold(id, value, what.hold);
        else setValue(id, 0, what.kind == TEMP ? "float" : "int", value);
    }

    /**
     * Put the function back after a broken test. A key toggles, so it is pressed only when
     * the state was read and differs; a plain value is harmless to repeat.
     */
    private static void giveBack(Guard g, int settleMs) {
        if (g == null || g.done) return;
        g.done = true;
        if (!g.dirty) return;
        log("return " + g.what.action + " id=" + hex(g.id) + " to " + g.before);
        try {
            sleep(settleMs);
            double now = readNumber(g.readId);
            if (g.what.kind != KEY) {
                if (now != g.before) apply(g.what, g.id, g.back);
            } else if (g.down != 0) {
                for (int n = 0; n < 8 && now > g.before; n++) {
                    hold(g.down, "1", g.what.hold);
                    sleep(700);
                    double next = readNumber(g.readId);
                    if (!(next < now)) break;
                    now = next;
                }
            } else if (!Double.isNaN(now) && now != g.before) {
                apply(g.what, g.id, g.back);
                sleep(700);
            }
            log("returned: read id=" + hex(g.readId) + " = " + readNumber(g.readId));
        } catch (Throwable t) {
            log("ERR return " + rootMsg(t));
        }
    }

    /** Numeric value or NaN; never opens a permissive window. */
    private static double readNumber(int id) {
        try {
            Object p = prop();
            Object v = p.getClass().getMethod("getCarPropertyValue", int.class, int.class).invoke(p, id, 0);
            Object raw = v == null ? null : v.getClass().getMethod("getValue").invoke(v);
            return raw instanceof Number ? ((Number) raw).doubleValue() : Double.NaN;
        } catch (Throwable t) {
            logReadErr(id, rootMsg(t));
            return Double.NaN;
        }
    }

    /** Blocking line reader on the FIFO (O_RDWR so open never waits for a writer). */
    private static void readLoop() throws Exception {
        FileDescriptor fd = Os.open(FIFO, OsConstants.O_RDWR, 0);
        log("fifo open");
        byte[] buf = new byte[512];
        StringBuilder line = new StringBuilder();
        while (true) {
            int n;
            try {
                n = Os.read(fd, buf, 0, buf.length);
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EINTR) continue;
                throw e;
            }
            if (n <= 0) {
                sleep(20);
                continue;
            }
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == '\n') {
                    String cmd = line.toString().trim();
                    line.setLength(0);
                    if (cmd.length() > 0) execute(cmd);
                } else if (line.length() < 1024) {
                    line.append((char) (b & 0xff));
                }
            }
        }
    }

    /** Executes one line; any failure is rethrown so the caller replies ERR, not OK. */
    private static void handle(String line) throws Exception {
        String[] a = line.split("\\s+");
        if (a.length == 0) return;
        if (a[0].equals("q") || a[0].equals("quit")) {
            log("quit");
            System.exit(0);
            return;
        }
        if (a[0].equals("p") && a.length >= 3) {
            int id = parseId(a[1]);
            requireAllowed(id);
            press(id, (int) clamp(parseId(a[2]), 0, 5000));
            return;
        }
        if (a[0].equals("s") && a.length >= 5) {
            int id = parseId(a[1]);
            requireAllowed(id);
            int area = parseId(a[2]);
            String type = a[3].toLowerCase();
            setValue(id, area, type, a[4]);
            log("s id=" + hex(id) + " area=" + area + " " + type + "=" + parseValue(type, a[4]) + " ok");
            return;
        }
        throw new IllegalArgumentException("usage: " + line);
    }

    private static void requireAllowed(int id) {
        for (int allowed : ALLOWED) {
            if (allowed == id) return;
        }
        throw new SecurityException("property not allowed: " + hex(id));
    }

    /** Press: set 1, hold, set 0. The daemon holds the pause, not the app. */
    private static void press(int id, int holdMs) throws Exception {
        long t0 = System.currentTimeMillis();
        hold(id, "1", holdMs);
        log("p id=" + hex(id) + " hold=" + holdMs + " " + (System.currentTimeMillis() - t0) + "ms ok");
        if (id == FAN_UP || id == FAN_DOWN) {
            // Actual readback after the press, not target +/- 1: a press at the
            // limit changes nothing and the prediction would lie to the next step.
            sleep(120);
            publishFan(readInt(FAN_STATUS));
        }
    }

    /** Set a value, wait, set 0: a key press or a mode code. */
    private static void hold(int id, String value, int holdMs) throws Exception {
        boolean set = false;
        try {
            heldId = id;
            setValue(id, 0, "int", value);
            set = true;
        } finally {
            if (set) {
                sleep(holdMs);
                try {
                    release(id);
                } finally {
                    heldId = 0;
                }
            } else {
                heldId = 0;
            }
        }
    }

    /**
     * set 0 with one retry on a fresh proxy: a single transient failure used to leave the
     * key at 1 (held on the HVAC ECU) with nobody left to release it.
     */
    private static void release(int id) throws Exception {
        try {
            setValue(id, 0, "int", "0");
        } catch (Throwable first) {
            log("ERR release id=" + hex(id) + " " + rootMsg(first) + ", retry");
            prop = null;
            sleep(100);
            setValue(id, 0, "int", "0");
        }
    }

    /** Publishes the fan level (raw 0..8 -> UI level 1..9) for the next press direction. */
    private static void publishFan(int raw) {
        if (raw < 0) return;
        int level = Math.max(0, Math.min(FAN_RAW_MAX, raw)) + 1;
        writeText(STATE, "fan=" + level + "\n");
    }

    private static int readInt(int id) {
        Throwable first;
        try {
            int v = readIntRaw(id);
            synchronized (lastReadErr) {
                lastReadErr.remove(id);
            }
            return v;
        } catch (Throwable t) {
            first = t;
        }
        if (!isDead(first) && !isPermission(first)) {
            logReadErr(id, rootMsg(first));
            return -1;
        }
        if (isDead(first) && !isPermission(first)) {
            // CarService restarted: a fresh proxy is usually enough, no SELinux window.
            prop = null;
            try {
                return readIntRaw(id);
            } catch (Throwable again) {
                log("ERR read id=" + hex(id) + " after reopen " + rootMsg(again)
                        + " first=" + rootMsg(first));
                if (!isDead(again) && !isPermission(again)) return -1;
            }
        }
        try {
            return permissiveRead(id, first);
        } catch (PermReadCooldown c) {
            // Polling under cooldown: one log line per cooldown period, not per poll.
            long now = System.currentTimeMillis();
            if (now - lastCooldownLogAt >= PERM_READ_COOLDOWN_MS || now < lastCooldownLogAt) {
                lastCooldownLogAt = now;
                log("ERR read id=" + hex(id) + " permissive cooldown first=" + rootMsg(first));
            }
            return -1;
        } catch (Throwable t) {
            log("ERR permissive read id=" + hex(id) + " " + rootMsg(t) + " first=" + rootMsg(first));
            return -1;
        }
    }

    /** Last plain read error per property: polling repeats it, the log gets it once per change. */
    private static final java.util.Map<Integer, String> lastReadErr = new java.util.HashMap<>();

    private static void logReadErr(int id, String msg) {
        synchronized (lastReadErr) {
            if (msg.equals(lastReadErr.get(id))) return;
            lastReadErr.put(id, msg);
        }
        log("ERR read id=" + hex(id) + " " + msg);
    }

    private static int readIntRaw(int id) throws Exception {
        Object p = prop();
        Method m;
        try {
            m = p.getClass().getMethod("getCarPropertyValue", int.class, int.class);
        } catch (NoSuchMethodException e) {
            m = p.getClass().getMethod("getProperty", int.class, int.class);
        }
        Object v = m.invoke(p, id, 0);
        Object raw = v == null ? null : v.getClass().getMethod("getValue").invoke(v);
        return raw instanceof Integer ? ((Integer) raw).intValue() : -1;
    }

    private static void setValue(int id, int area, String type, String raw) throws Exception {
        try {
            write(id, area, type, raw);
        } catch (Throwable t) {
            if (!isDead(t) && !isPermission(t)) throw t;
            if (isDead(t) && !isPermission(t)) {
                // CarService restarted: re-acquire carProperty() and retry once without
                // touching SELinux; only a repeated failure earns a permissive window.
                prop = null;
                try {
                    write(id, area, type, raw);
                    return;
                } catch (Throwable again) {
                    log("ERR write id=" + hex(id) + " after reopen " + rootMsg(again)
                            + " first=" + rootMsg(t));
                    if (!isDead(again) && !isPermission(again)) throw asException(again);
                }
            }
            prop = null;
            permissiveWrite(id, area, type, raw, t);
        }
    }

    /** Polling g/a must not flap SELinux: at most one permissive read window per this period. */
    private static final long PERM_READ_COOLDOWN_MS = 30_000L;
    private static final Object PERM_READ_LOCK = new Object();
    private static long lastPermReadAt = 0L;

    /** permissiveRead refused by the cooldown; cause = the original read failure. */
    private static final class PermReadCooldown extends Exception {
        PermReadCooldown(Throwable first) {
            super("permissive read cooldown", first);
        }
    }

    private static volatile long lastCooldownLogAt = 0L;

    private static boolean claimPermissiveRead() {
        synchronized (PERM_READ_LOCK) {
            long now = System.currentTimeMillis();
            if (lastPermReadAt != 0L && now >= lastPermReadAt
                    && now - lastPermReadAt < PERM_READ_COOLDOWN_MS) {
                return false;
            }
            lastPermReadAt = now;
            return true;
        }
    }

    private static Exception asException(Throwable t) {
        return t instanceof Exception ? (Exception) t : new IllegalStateException(rootMsg(t));
    }

    private static void permissiveWrite(int id, int area, String type, String raw, Throwable first) throws Exception {
        log("permissive write id=" + hex(id) + " first=" + rootMsg(first));
        EvoSelinuxHold hold = EvoSelinuxHold.acquire("hvacd");
        boolean opened = false;
        try {
            String prev = enforce();
            opened = "Enforcing".equals(prev);
            if (!opened && !"Permissive".equals(prev)) throw asException(first);
            if (opened) {
                hold.markOwed();
                exec("setenforce 0");
            }
            prop = null;
            write(id, area, type, raw);
            log("permissive write id=" + hex(id) + (opened ? "" : " (foreign window)"));
        } finally {
            releaseHold(hold);
        }
    }

    private static int permissiveRead(int id, Throwable first) throws Exception {
        if (!claimPermissiveRead()) {
            // No setenforce; the cause is kept, logging is left to the caller (once per window).
            throw new PermReadCooldown(first);
        }
        log("permissive read id=" + hex(id) + " first=" + rootMsg(first));
        EvoSelinuxHold hold = EvoSelinuxHold.acquire("hvacd");
        try {
            String prev = enforce();
            boolean opened = "Enforcing".equals(prev);
            if (!opened && !"Permissive".equals(prev)) throw asException(first);
            if (opened) {
                hold.markOwed();
                exec("setenforce 0");
            }
            prop = null;
            int v = readIntRaw(id);
            log("permissive read id=" + hex(id) + (opened ? "" : " (foreign window)"));
            return v;
        } finally {
            releaseHold(hold);
        }
    }

    private static void releaseHold(EvoSelinuxHold hold) {
        int r = hold.release(SETENFORCE_1);
        if (r == EvoSelinuxHold.DEFERRED_TO_OTHER) {
            log("permissive window: enforcing deferred to another holder");
        } else if (r == EvoSelinuxHold.FAILED) {
            log("ERR permissive window: enforcing NOT restored, debt kept");
        }
    }

    private static void write(int id, int area, String type, String raw) throws Exception {
        Object p = prop();
        Object value = parseValue(type, raw);
        Class<?> cpv = Class.forName("android.car.hardware.CarPropertyValue");
        Object cv = cpv.getConstructor(int.class, int.class, Object.class)
                .newInstance(id, area, value);
        Class<?> listener = Class.forName("android.car.hardware.property.ICarPropertyEventListener");
        Method m = p.getClass().getMethod("setProperty", cpv, listener);
        m.invoke(p, cv, writeListener(listener));
    }

    /** One listener for the daemon's lifetime, as CarPropertyManager does. */
    private static Object writeListener;

    /**
     * AOSP 11 CarPropertyService.setProperty keeps a Client (linkToDeath) per listener binder until
     * that binder dies; a new Binder per write leaked one Client in CarService and one JNI
     * global ref here on every write of this long-lived daemon.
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

    /** CarService restarted: the cached ICarProperty proxy is dead for good. */
    private static boolean isDead(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof android.os.DeadObjectException) return true;
        }
        return false;
    }

    private static boolean isPermission(Throwable t) {
        String m = rootMsg(t).toLowerCase();
        return m.contains("selinux") || m.contains("permission") || m.contains("avc")
                || m.contains("denied") || m.contains("securityexception");
    }

    private static String enforce() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", "getenforce"});
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line = r.readLine();
            r.close();
            p.waitFor();
            return line == null ? "" : line.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static synchronized Object prop() throws Exception {
        Object p = prop;
        if (p == null) {
            p = carProperty();
            prop = p;
        }
        return p;
    }

    /** ServiceManager -> ICar.Stub -> getCarService("property") -> ICarProperty.Stub. */
    private static Object carProperty() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder car = (IBinder) sm.getMethod("getService", String.class).invoke(null, "car_service");
        if (car == null) throw new IllegalStateException("car_service not running");

        Object iCar = asInterface("android.car.ICar$Stub", car);
        Method getCarService = Class.forName("android.car.ICar").getMethod("getCarService", String.class);
        IBinder propBinder = (IBinder) getCarService.invoke(iCar, "property");
        if (propBinder == null) throw new IllegalStateException("getCarService(property) returned null");

        return asInterface("android.car.hardware.property.ICarProperty$Stub", propBinder);
    }

    private static Object asInterface(String stub, IBinder b) throws Exception {
        return Class.forName(stub).getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    private static Object parseValue(String type, String raw) {
        if (type.equals("float")) return Float.parseFloat(raw);
        // Boolean.parseBoolean("1") is false: `s <id> <area> bool 1` silently wrote false.
        if (type.equals("bool")) return "1".equals(raw.trim()) || Boolean.parseBoolean(raw.trim());
        return Integer.parseInt(raw);
    }

    private static void releaseHeld() {
        int id = heldId;
        if (id == 0) return;
        try {
            setValue(id, 0, "int", "0");
            log("release id=" + hex(id));
        } catch (Throwable t) {
            log("ERR release " + rootMsg(t));
        }
    }

    private static void ensureDir() {
        File dir = new File(DIR);
        if (!dir.exists()) dir.mkdirs();
    }

    /**
     * Single-instance guard: держим эксклюзивный lock на hvacd.pid до выхода
     * процесса. Второй демон (гонка запуска) сразу завершается, иначе два
     * читателя FIFO распределяли команды случайно.
     */
    private static boolean acquireLock() {
        try {
            RandomAccessFile f = new RandomAccessFile(PID_FILE, "rw");
            FileLock lock = f.getChannel().tryLock();
            if (lock == null) {
                f.close();
                return false;
            }
            // Static references keep file/lock alive for the whole process lifetime.
            lockFile = f;
            pidLock = lock;
            f.setLength(0);
            f.write((android.os.Process.myPid() + "\n").getBytes(StandardCharsets.UTF_8));
            f.getFD().sync();
            exec("chmod 600 " + PID_FILE);
            return true;
        } catch (Throwable t) {
            log("ERR pid lock " + rootMsg(t));
            return false;
        }
    }

    /**
     * Per-install token for TCP: any local app could otherwise write arbitrary
     * CarProperty. The file is 0600 root; the app reads it through local ADB once
     * and sends `AUTH <token>` before its first command.
     */
    private static boolean ensureToken() {
        try {
            File f = new File(TOKEN_FILE);
            if (f.exists()) {
                byte[] b = new byte[128];
                FileInputStream in = new FileInputStream(f);
                int n;
                try {
                    n = in.read(b);
                } finally {
                    in.close();
                }
                if (n > 0) token = new String(b, 0, n, StandardCharsets.UTF_8).trim();
            }
            if (token.isEmpty()) {
                // Create the file first (umask 077 from the launcher makes it 0600)
                // and only then write the secret into it.
                FileOutputStream out = new FileOutputStream(TOKEN_FILE, false);
                try {
                    out.write("".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } finally {
                    out.close();
                }
                exec("chmod 600 " + TOKEN_FILE);
                StringBuilder sb = new StringBuilder();
                SecureRandom rnd = new SecureRandom();
                for (int i = 0; i < 24; i++) {
                    sb.append(Character.forDigit(rnd.nextInt(16), 16));
                }
                token = sb.toString();
                writeText(TOKEN_FILE, token + "\n");
            }
            exec("chmod 600 " + TOKEN_FILE);
            log("token ready");
            return !token.isEmpty();
        } catch (Throwable t) {
            log("ERR token " + rootMsg(t));
            token = "";
            return false;
        }
    }

    private static void ensureFifo() {
        try {
            File f = new File(FIFO);
            // A regular file at the FIFO path (from a failed redirect) must go away.
            if (f.exists() && f.isFile()) f.delete();
            if (!f.exists()) {
                try {
                    Os.mkfifo(FIFO, 0600);
                } catch (Throwable t) {
                    exec("mkfifo " + FIFO);
                }
            }
            exec("chmod 600 " + FIFO);
            File log = new File(LOG);
            if (!log.exists()) exec("touch " + LOG);
            exec("chmod 600 " + LOG);
        } catch (Throwable t) {
            log("ERR fifo " + rootMsg(t));
        }
    }

    private static final Runnable SETENFORCE_1 = new Runnable() {
        public void run() {
            exec("setenforce 1");
        }
    };

    private static void exec(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            p.waitFor();
        } catch (Throwable ignored) {
        }
    }

    /** Append to the log; rotate to .1 when the file grows past ~64 KiB. */
    private static void log(String msg) {
        synchronized (LOG_LOCK) {
            try {
                File f = new File(LOG);
                if (f.length() > LOG_MAX) {
                    File old = new File(LOG + ".1");
                    old.delete();
                    f.renameTo(old);
                }
                FileOutputStream out = new FileOutputStream(LOG, true);
                try {
                    out.write((System.currentTimeMillis() + " " + msg + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } finally {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeText(String path, String text) {
        try {
            FileOutputStream out = new FileOutputStream(path, false);
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable t) {
            log("ERR state " + rootMsg(t));
        }
    }

    private static long clamp(long v, long min, long max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (Throwable ignored) {
        }
    }

    private static int parseId(String s) {
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) return (int) Long.parseLong(s.substring(2), 16);
        return (int) Long.parseLong(s);
    }

    private static String hex(int v) {
        return "0x" + Integer.toHexString(v);
    }

    private static String rootMsg(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
