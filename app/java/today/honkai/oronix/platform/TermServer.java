package today.honkai.oronix.platform;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Localhost-only HTTP + RFC 6455 WebSocket transport serving offline xterm.js assets and
 * bounded scrollback. Owns sockets only; PTY reads and process lifecycle live in the manager.
 */
final class TermServer implements AutoCloseable {
    @FunctionalInterface
    interface AssetOpener {
        InputStream open(String assetPath) throws IOException;
    }

    interface InputSink {
        void onInput(byte[] data);
        void onResize(int cols, int rows);
    }

    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int SCROLLBACK_CAP = 65536;

    /** Use blocking HTTP until upgrade. WebSocket writes can then wait for
     * capacity or end-of-output, without interrupting a healthy client's tail. */
    private final class WsConnection extends InputStream {
        final Socket sock;
        final SocketChannel channel;
        final Object writeLock = new Object();
        Selector readable, writable;

        WsConnection(Socket sock) {
            this.sock = sock;
            this.channel = sock.getChannel();
        }

        void upgrade() throws IOException {
            channel.configureBlocking(false);
            readable = Selector.open();
            writable = Selector.open();
            channel.register(readable, SelectionKey.OP_READ);
            channel.register(writable, SelectionKey.OP_WRITE);
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }

        @Override public int read(byte[] data, int off, int len) throws IOException {
            if (len == 0) return 0;
            ByteBuffer dst = ByteBuffer.wrap(data, off, len);
            int n;
            while ((n = channel.read(dst)) == 0) {
                readable.select();
                readable.selectedKeys().clear();
            }
            return n;
        }

        void writeFrame(int headerByte, byte[] data, int off, int len) throws IOException {
            ByteBuffer header = ByteBuffer.allocate(10);
            header.put((byte) headerByte);
            if (len < 126) header.put((byte) len);
            else if (len <= 65535) header.put((byte) 126).putShort((short) len);
            else header.put((byte) 127).putLong(len);
            header.flip();
            ByteBuffer payload = ByteBuffer.wrap(data, off, len);
            ByteBuffer[] frame = {header, payload};
            synchronized (writeLock) {
                try {
                    while (header.hasRemaining() || payload.hasRemaining()) {
                        if (channel.write(frame) > 0) continue;
                        if (!isOpen()) throw new IOException("Terminal output ended");
                        writable.select();
                        writable.selectedKeys().clear();
                    }
                } catch (ClosedSelectorException closed) {
                    throw new IOException(closed);
                }
            }
        }

        void closeSocket() {
            closeQuietly(sock);
            closeQuietly(readable);
            closeQuietly(writable);
        }
    }

    private final AssetOpener assets;
    private final InputSink inputSink;
    private final String token;
    private final ServerSocket server;

    // Leaf lock: never perform blocking socket I/O while holding stateLock.
    // Lock hierarchy when both are taken: WsConnection.writeLock -> stateLock.
    private final Object stateLock = new Object();
    private final byte[] scrollback = new byte[SCROLLBACK_CAP];
    private int scrollLen;
    private final Set<Socket> openSockets = new HashSet<>();
    private WsConnection activeWs;

    TermServer(AssetOpener assets, InputSink inputSink) throws IOException {
        this.assets = Objects.requireNonNull(assets, "assets");
        this.inputSink = Objects.requireNonNull(inputSink, "inputSink");
        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : rnd) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        this.token = sb.toString();
        this.server = ServerSocketChannel.open().socket();
        try {
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            Thread acceptThread = new Thread(this::acceptLoop, "TermServer-Accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        } catch (Throwable t) {
            closeQuietly(server);
            throw t;
        }
    }

    boolean isOpen() {
        return !server.isClosed();
    }

    int localPort() {
        return server.getLocalPort();
    }

    String pageUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/?token=" + token;
    }

    /** Records PTY output into scrollback and pushes it to the current WebSocket client if open. */
    void publishOutput(byte[] data, int off, int len) {
        if (data == null || len <= 0) return;
        WsConnection target;
        synchronized (stateLock) {
            appendScrollbackLocked(data, off, len);
            target = activeWs;
        }
        if (target == null) return;
        try {
            target.writeFrame(0x82, data, off, len);
        } catch (IOException e) {
            detachAndCloseWs(target);
        }
    }

    String recentTextTail(int maxBytes) {
        synchronized (stateLock) {
            if (scrollLen <= 0 || maxBytes <= 0) return "";
            int len = Math.min(scrollLen, maxBytes);
            return new String(scrollback, scrollLen - len, len, StandardCharsets.UTF_8);
        }
    }

    /** Stop accepting connections and break backpressure on a stalled writer.
     * The PTY reader can still send queued bytes while the socket is writable. */
    void endOutput() {
        closeQuietly(server);
        synchronized (stateLock) {
            if (activeWs != null) activeWs.writable.wakeup();
        }
    }

    /** Closes listening and client sockets without acquiring per-connection write locks. */
    @Override
    public void close() {
        closeQuietly(server);
        List<Socket> toClose;
        WsConnection ws;
        synchronized (stateLock) {
            ws = activeWs;
            activeWs = null;
            toClose = new ArrayList<>(openSockets);
            openSockets.clear();
        }
        if (ws != null) ws.closeSocket();
        for (Socket s : toClose) closeQuietly(s);
    }

    private void appendScrollbackLocked(byte[] src, int off, int n) {
        if (n >= SCROLLBACK_CAP) {
            System.arraycopy(src, off + n - SCROLLBACK_CAP, scrollback, 0, SCROLLBACK_CAP);
            scrollLen = SCROLLBACK_CAP;
            return;
        }
        if (scrollLen + n > SCROLLBACK_CAP) {
            int drop = scrollLen + n - SCROLLBACK_CAP;
            System.arraycopy(scrollback, drop, scrollback, 0, scrollLen - drop);
            scrollLen -= drop;
        }
        System.arraycopy(src, off, scrollback, scrollLen, n);
        scrollLen += n;
    }

    private byte[] snapshotScrollbackLocked() {
        byte[] copy = new byte[scrollLen];
        System.arraycopy(scrollback, 0, copy, 0, scrollLen);
        return copy;
    }

    private void detachAndCloseWs(WsConnection target) {
        synchronized (stateLock) {
            if (activeWs == target) activeWs = null;
            openSockets.remove(target.sock);
        }
        target.closeSocket();
    }

    private void removeAndCloseSocket(Socket sock, WsConnection ws) {
        synchronized (stateLock) {
            openSockets.remove(sock);
            if (ws != null && activeWs == ws) activeWs = null;
        }
        if (ws != null) ws.closeSocket();
        else closeQuietly(sock);
    }

    private void acceptLoop() {
        while (isOpen()) {
            Socket sock;
            try {
                sock = server.accept();
            } catch (IOException e) {
                if (!isOpen()) break;
                continue;
            }
            synchronized (stateLock) {
                if (!isOpen()) {
                    closeQuietly(sock);
                    break;
                }
                openSockets.add(sock);
            }
            try {
                sock.setTcpNoDelay(true);
                Thread t = new Thread(() -> handleClient(sock), "TermServer-Client");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                removeAndCloseSocket(sock, null);
            }
        }
    }

    private void handleClient(Socket sock) {
        WsConnection conn = new WsConnection(sock);
        try {
            InputStream in = new BufferedInputStream(conn);
            OutputStream out = sock.getOutputStream();
            String reqLine = readLine(in);
            if (reqLine == null) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String rawTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            int originCount = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) {
                    String k = line.substring(0, c).trim().toLowerCase(Locale.US);
                    String v = line.substring(c + 1).trim();
                    if ("origin".equals(k)) originCount++;
                    headers.put(k, v);
                }
            }

            String path = rawTarget;
            String query = "";
            int q = rawTarget.indexOf('?');
            if (q >= 0) {
                path = rawTarget.substring(0, q);
                query = rawTarget.substring(q + 1);
            }

            if ("/ws".equals(path)) {
                if (!hasValidToken(query)
                        || originCount > 1
                        || !DiagnosticsLogic.isAllowedTermWsOrigin(headers.get("origin"), server.getLocalPort())) {
                    sendHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                String key = headers.get("sec-websocket-key");
                if (key == null) return;
                String accept = computeWsAccept(key);
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                conn.upgrade();
                WsConnection prev;
                synchronized (conn.writeLock) {
                    byte[] snap;
                    synchronized (stateLock) {
                        if (!isOpen()) return;
                        prev = activeWs;
                        activeWs = conn;
                        snap = snapshotScrollbackLocked();
                    }
                    // Close the previous client outside stateLock and without taking prev.writeLock.
                    if (prev != null) prev.closeSocket();
                    if (snap.length > 0) {
                        try {
                            conn.writeFrame(0x82, snap, 0, snap.length);
                        } catch (IOException e) {
                            conn.closeSocket();
                            throw e;
                        }
                    }
                }
                wsReadLoop(conn, in);
                return;
            }

            if ("/".equals(path) || "/index.html".equals(path)) {
                if (!hasValidToken(query)) {
                    sendHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                serveAsset(out, "term/index.html", "text/html; charset=utf-8");
            } else if ("/xterm.min.js".equals(path)) {
                serveAsset(out, "term/xterm.min.js", "application/javascript");
            } else if ("/addon-fit.min.js".equals(path)) {
                serveAsset(out, "term/addon-fit.min.js", "application/javascript");
            } else if ("/addon-image.min.js".equals(path)) {
                serveAsset(out, "term/addon-image.min.js", "application/javascript");
            } else if ("/addon-image.js.LICENSE.txt".equals(path)) {
                serveAsset(out, "term/addon-image.js.LICENSE.txt", "text/plain; charset=utf-8");
            } else if ("/xterm.css".equals(path)) {
                serveAsset(out, "term/xterm.css", "text/css");
            } else {
                sendHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        } finally {
            removeAndCloseSocket(sock, conn);
        }
    }

    private void wsReadLoop(WsConnection conn, InputStream in) throws IOException {
        // The listener closes at child exit. This client can still receive the tail.
        while (conn.channel.isOpen()) {
            int b0 = in.read();
            if (b0 < 0) break;
            int b1 = in.read();
            if (b1 < 0) break;
            int opcode = b0 & 0x0f;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) {
                int h = in.read();
                int l = in.read();
                if (h < 0 || l < 0) break;
                len = ((h & 0xff) << 8) | (l & 0xff);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int v = in.read();
                    if (v < 0) return;
                    len = (len << 8) | (v & 0xff);
                }
            }
            if (len > 1024 * 1024) break;
            byte[] mask = new byte[4];
            if (masked && !readExact(in, mask, 4)) break;
            byte[] payload = new byte[(int) len];
            if (len > 0 && !readExact(in, payload, (int) len)) break;
            if (masked) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            synchronized (stateLock) {
                if (activeWs != conn) return;
            }
            if (opcode == 0x8) break;
            if (opcode == 0x9) {
                conn.writeFrame(0x8A, payload, 0, payload.length);
                continue;
            }
            if ((opcode == 0x1 || opcode == 0x2) && payload.length >= 1) {
                byte kind = payload[0];
                if (kind == 0 && payload.length > 1) {
                    inputSink.onInput(Arrays.copyOfRange(payload, 1, payload.length));
                } else if (kind == 1 && payload.length > 1) {
                    String s = new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8);
                    int comma = s.indexOf(',');
                    if (comma > 0) {
                        try {
                            int cols = Integer.parseInt(s.substring(0, comma).trim());
                            int rows = Integer.parseInt(s.substring(comma + 1).trim());
                            inputSink.onResize(cols, rows);
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
        }
    }

    private void serveAsset(OutputStream out, String assetPath, String mime) throws IOException {
        try (InputStream is = assets.open(assetPath)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            sendHttp(out, 200, mime, baos.toByteArray());
        }
    }

    private boolean hasValidToken(String query) {
        if (query == null || query.isEmpty()) return false;
        String expected = "token=" + token;
        for (String part : query.split("&")) {
            if (expected.equals(part)) return true;
        }
        return false;
    }

    private static void sendHttp(OutputStream out, int code, String mime, byte[] body) throws IOException {
        String status = code == 200 ? "OK" : (code == 403 ? "Forbidden" : "Not Found");
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n"
            + "Content-Type: " + mime + "\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String computeWsAccept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] hash = sha1.digest((key + WS_MAGIC).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 8192) throw new IOException("Header line too long");
        }
        if (b < 0 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private static boolean readExact(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignored) {}
    }
}
