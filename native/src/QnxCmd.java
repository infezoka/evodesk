import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * QnxCmd — telnet-клиент EvoDeck к QNX (172.16.1.5:23) для root-shell.
 *
 * Запуск:
 *   app_process /system/bin QnxCmd '' '' <timeoutMs>
 *
 * Скрипт читается из stdin (обычно заканчивается `echo __END__`), отправляется
 * в QNX после логина root (без пароля), stdout — вывод шелла до `__END__` или
 * таймаута. inetd QNX банит при >40 подключений/мин — один вызов = одна сессия.
 */
public class QnxCmd {
    private static final String HOST = "172.16.1.5";
    private static final int PORT = 23;
    private static final int DEFAULT_TIMEOUT_MS = 30_000;
    private static final int MAX_TIMEOUT_MS = 120_000;
    private static final int IAC = 255;
    private static final int DONT = 254;
    private static final int DO = 253;
    private static final int WONT = 252;
    private static final int WILL = 251;
    private static final int SB = 250;
    private static final int SE = 240;

    public static void main(String[] args) {
        int rc = 1;
        try {
            int timeoutMs = parseTimeout(args);
            byte[] script = readScript();
            if (script.length == 0) {
                System.err.println("QNXCMD_FAIL пустой скрипт");
                rc = 1;
            } else {
                rc = run(script, timeoutMs);
            }
        } catch (Throwable t) {
            // NoSuchMethodError и прочие ошибки среды не должны оставлять пустой вывод без метки.
            System.err.println("QNXCMD_FAIL " + t.getClass().getSimpleName() + ": " + t.getMessage());
            rc = 1;
        }
        System.exit(rc);
    }

    private static int parseTimeout(String[] args) {
        // app_process передаёт: QnxCmd '' '' <timeout>
        for (int i = args.length - 1; i >= 0; i--) {
            String a = args[i] == null ? "" : args[i].trim();
            if (a.isEmpty()) continue;
            try {
                long v = Long.parseLong(a);
                if (v > 0) return (int) Math.min(MAX_TIMEOUT_MS, Math.max(1_000L, v));
            } catch (NumberFormatException ignored) {
            }
        }
        return DEFAULT_TIMEOUT_MS;
    }

    private static byte[] readScript() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        InputStream in = System.in;
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        // ByteArrayOutputStream.toString(Charset) есть только с API 33; new String совместим с API 26+.
        String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        if (text.isEmpty()) return new byte[0];
        if (!text.endsWith("\n")) text += "\n";
        if (!text.contains("__END__")) text += "echo __END__\n";
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static int run(byte[] script, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(HOST, PORT), Math.min(5_000, timeoutMs));
            socket.setSoTimeout(200);
            socket.setTcpNoDelay(true);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String received = "";
            boolean loginSent = false;
            boolean passwordSent = false;
            boolean scriptSent = false;
            long loginAt = 0L;
            long lastDataAt = System.currentTimeMillis();
            ByteArrayOutputStream raw = new ByteArrayOutputStream(4096);
            int iacState = 0; // 0=normal, 1=after IAC, 2=after DO/WILL, 3=in SB, 4=SB after IAC
            int iacCmd = 0;
            byte[] buf = new byte[2048];

            while (System.currentTimeMillis() < deadline) {
                boolean got;
                try {
                    int n = in.read(buf);
                    if (n < 0) {
                        got = false;
                        if (scriptSent) break;
                        // сервер закрыл до логина/скрипта
                        System.err.println("QNXCMD_FAIL соединение закрыто");
                        return 1;
                    }
                    got = n > 0;
                    lastDataAt = System.currentTimeMillis();
                    for (int k = 0; k < n; k++) {
                        int b = buf[k] & 0xFF;
                        if (iacState == 0) {
                            if (b == IAC) {
                                iacState = 1;
                            } else {
                                raw.write(b);
                            }
                        } else if (iacState == 1) {
                            if (b == IAC) {
                                raw.write(IAC);
                                iacState = 0;
                            } else if (b == DO || b == WILL || b == DONT || b == WONT) {
                                iacCmd = b;
                                iacState = 2;
                            } else if (b == SB) {
                                iacState = 3;
                            } else {
                                iacState = 0;
                            }
                        } else if (iacState == 2) {
                            // Отвечаем WONT на DO и DONT на WILL, чтобы не включать опции.
                            if (iacCmd == DO) {
                                out.write(new byte[]{(byte) IAC, (byte) WONT, (byte) b});
                            } else if (iacCmd == WILL) {
                                out.write(new byte[]{(byte) IAC, (byte) DONT, (byte) b});
                            }
                            out.flush();
                            iacState = 0;
                        } else if (iacState == 3) {
                            if (b == IAC) iacState = 4;
                        } else if (iacState == 4) {
                            iacState = (b == SE) ? 0 : 3;
                        }
                    }
                    if (got && raw.size() > 0) {
                        byte[] chunk = raw.toByteArray();
                        raw.reset();
                        System.out.write(chunk);
                        System.out.flush();
                        String text = new String(chunk, StandardCharsets.UTF_8);
                        received += text;
                        if (received.length() > 16_384) {
                            received = received.substring(received.length() - 8_192);
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                    got = false;
                }

                String lower = received.toLowerCase();
                if (!scriptSent) {
                    if (!loginSent && lower.contains("login:")) {
                        out.write("root\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        loginSent = true;
                        loginAt = System.currentTimeMillis();
                    } else if (loginSent && !passwordSent && lower.contains("password:")) {
                        // received keeps "password:", so without the flag an empty line
                        // went out on every 200 ms poll until the script was sent.
                        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        passwordSent = true;
                    }
                    if (loginSent && lower.contains("login incorrect")) {
                        System.err.println("QNXCMD_FAIL login incorrect");
                        return 1;
                    }
                }
                if (loginSent && !scriptSent) {
                    long since = System.currentTimeMillis() - loginAt;
                    boolean prompt = received.endsWith("# ") || received.endsWith("$ ")
                            || received.endsWith("#") || received.endsWith("$");
                    if (prompt || since >= 1_500L) {
                        String s = new String(script, StandardCharsets.UTF_8)
                                .replace("\r\n", "\n").replace("\n", "\r\n");
                        out.write(s.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        scriptSent = true;
                    }
                }
                // If the shell echoes input, the echoed line "echo __END__" arrives before the
                // commands ran: only the marker printed by echo itself ends the session.
                if (scriptSent && received.replace("echo __END__", "").contains("__END__")) {
                    // Даём серверу дописать хвост после маркера.
                    Thread.sleep(150L);
                    drain(in, raw);
                    if (raw.size() > 0) {
                        System.out.write(raw.toByteArray());
                        System.out.flush();
                    }
                    return 0;
                }
                // Если после скрипта давно нет данных — завершаем по таймауту ниже.
                if (got && lastDataAt == 0L) lastDataAt = System.currentTimeMillis();
            }
            if (!scriptSent) {
                System.err.println("QNXCMD_FAIL не дождались логина QNX");
            } else {
                System.err.println("QNXCMD_TIMEOUT " + timeoutMs + "ms");
            }
            return 1;
        } catch (IOException e) {
            System.err.println("QNXCMD_FAIL " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static void drain(InputStream in, ByteArrayOutputStream raw) {
        try {
            int avail = in.available();
            if (avail <= 0) return;
            byte[] b = new byte[Math.min(avail, 8192)];
            int n = in.read(b);
            if (n > 0) {
                for (int i = 0; i < n; i++) {
                    if ((b[i] & 0xFF) != IAC) raw.write(b[i]);
                }
            }
        } catch (IOException ignored) {
        }
    }
}
