package today.honkai.oronix.platform;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class TermServerTest {
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final String TEST_WS_KEY = "dGhlIHNhbXBsZSBub25jZQ==";
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        passed++;
    }

    private static final class RecordingSink implements TermServer.InputSink {
        final BlockingQueue<String> inputs = new LinkedBlockingQueue<>();
        final BlockingQueue<String> resizes = new LinkedBlockingQueue<>();

        @Override public void onInput(byte[] data) {
            inputs.add(new String(data, StandardCharsets.UTF_8));
        }

        @Override public void onResize(int cols, int rows) {
            resizes.add(cols + "x" + rows);
        }
    }

    private static final class WsFrame {
        final int opcode;
        final byte[] payload;

        WsFrame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }

        String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    private static TermServer.AssetOpener mapAssets(Map<String, String> files) {
        return path -> {
            String body = files.get(path);
            if (body == null) throw new IOException("missing asset: " + path);
            return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        };
    }

    private static String extractToken(TermServer server) {
        String url = server.pageUrl();
        int idx = url.indexOf("token=");
        check(idx > 0, "pageUrl missing token: " + url);
        String token = url.substring(idx + "token=".length());
        check(token.length() == 32, "128-bit hex token length");
        return token;
    }

    private static String httpRequest(int port, String rawRequest) throws IOException {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(3000);
            OutputStream out = sock.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            ByteArrayOutputStream resp = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = sock.getInputStream().read(buf)) > 0) {
                resp.write(buf, 0, n);
            }
            return resp.toString(StandardCharsets.UTF_8);
        }
    }

    private static Socket connectWs(int port, String pathAndQuery, String... extraHeaders) throws IOException {
        Socket sock = new Socket("127.0.0.1", port);
        sock.setSoTimeout(3000);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n");
        req.append("Host: 127.0.0.1:").append(port).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(TEST_WS_KEY).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        for (String h : extraHeaders) req.append(h).append("\r\n");
        req.append("\r\n");
        OutputStream out = sock.getOutputStream();
        out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return sock;
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while ((b = in.read()) >= 0) {
            hdr.write(b);
            if ((state == 0 || state == 2) && b == '\r') state++;
            else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) break;
            } else {
                state = 0;
            }
        }
        return hdr.toString(StandardCharsets.US_ASCII);
    }

    private static String expectedWsAccept(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        return Base64.getEncoder().encodeToString(
            sha1.digest((key + WS_MAGIC).getBytes(StandardCharsets.US_ASCII)));
    }

    private static void sendMaskedWsFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        byte[] mask = new byte[] { 0x12, 0x34, 0x56, 0x78 };
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | (opcode & 0x0f));
        int len = payload.length;
        if (len < 126) {
            frame.write(0x80 | len);
        } else if (len <= 65535) {
            frame.write(0x80 | 126);
            frame.write((len >> 8) & 0xff);
            frame.write(len & 0xff);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) frame.write((int) (((long) len >> (i * 8)) & 0xff));
        }
        frame.write(mask);
        for (int i = 0; i < len; i++) {
            frame.write(payload[i] ^ mask[i & 3]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    private static WsFrame readWsFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        int opcode = b0 & 0x0f;
        long len = b1 & 0x7f;
        if (len == 126) {
            int h = in.read();
            int l = in.read();
            if (h < 0 || l < 0) return null;
            len = ((h & 0xff) << 8) | (l & 0xff);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                int v = in.read();
                if (v < 0) return null;
                len = (len << 8) | (v & 0xff);
            }
        }
        byte[] payload = new byte[(int) len];
        int off = 0;
        while (off < payload.length) {
            int n = in.read(payload, off, payload.length - off);
            if (n < 0) return null;
            off += n;
        }
        return new WsFrame(opcode, payload);
    }

    private static void testHttpAssetsAndAuth() throws Exception {
        RecordingSink sink = new RecordingSink();
        Map<String, String> files = Map.of(
            "term/index.html", "<html>term</html>",
            "term/xterm.min.js", "/*js*/",
            "term/addon-fit.min.js", "/*fit*/",
            "term/xterm.css", "body{}"
        );
        try (TermServer srv = new TermServer(mapAssets(files), sink)) {
            int port = srv.localPort();
            String token = extractToken(srv);
            check(srv.isOpen(), "server open");

            String okIndex = httpRequest(port, "GET /?token=" + token + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(okIndex.startsWith("HTTP/1.1 200 OK\r\n"), "index 200");
            check(okIndex.contains("Content-Type: text/html; charset=utf-8\r\n"), "index content type");
            check(okIndex.endsWith("<html>term</html>"), "index body");

            String noToken = httpRequest(port, "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(noToken.startsWith("HTTP/1.1 403 Forbidden\r\n"), "index without token 403");

            String badToken = httpRequest(port, "GET /index.html?token=deadbeef HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(badToken.startsWith("HTTP/1.1 403 Forbidden\r\n"), "index wrong token 403");

            String js = httpRequest(port, "GET /xterm.min.js HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(js.startsWith("HTTP/1.1 200 OK\r\n") && js.endsWith("/*js*/"), "xterm.min.js");

            String fit = httpRequest(port, "GET /addon-fit.min.js HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(fit.startsWith("HTTP/1.1 200 OK\r\n") && fit.endsWith("/*fit*/"), "addon-fit.min.js");

            String css = httpRequest(port, "GET /xterm.css HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(css.startsWith("HTTP/1.1 200 OK\r\n") && css.endsWith("body{}"), "xterm.css");

            String missing = httpRequest(port, "GET /unknown HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            check(missing.startsWith("HTTP/1.1 404 Not Found\r\n"), "unknown 404");
        }
    }

    private static void testWsOriginAndTokenValidation() throws Exception {
        RecordingSink sink = new RecordingSink();
        try (TermServer srv = new TermServer(mapAssets(Map.of()), sink)) {
            int port = srv.localPort();
            String token = extractToken(srv);
            String accept = expectedWsAccept(TEST_WS_KEY);

            try (Socket s = connectWs(port, "/ws?token=wrong")) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 403 Forbidden\r\n"), "ws wrong token rejected");
            }
            try (Socket s = connectWs(port, "/ws?token=" + token, "Origin: http://evil.example:" + port)) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 403 Forbidden\r\n"), "ws cross origin rejected");
            }
            try (Socket s = connectWs(port, "/ws?token=" + token, "Origin: null")) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 403 Forbidden\r\n"), "ws null origin rejected");
            }
            try (Socket s = connectWs(port, "/ws?token=" + token,
                    "Origin: http://127.0.0.1:" + port,
                    "Origin: http://127.0.0.1:" + port)) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 403 Forbidden\r\n"), "ws duplicate origin rejected");
            }
            try (Socket s = connectWs(port, "/ws?token=" + token, "Origin: http://127.0.0.1:" + port)) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws 127.0.0.1 origin accepted");
                check(hdr.contains("Sec-WebSocket-Accept: " + accept + "\r\n"), "ws accept header matches");
            }
            try (Socket s = connectWs(port, "/ws?token=" + token, "Origin: http://localhost:" + port)) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws localhost origin accepted");
            }
            try (Socket s = connectWs(port, "/ws?token=" + token)) {
                String hdr = readHttpHeaders(s.getInputStream());
                check(hdr.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws absent origin accepted");
            }
        }
    }

    private static void testScrollbackLiveOutputInputResizeAndReconnect() throws Exception {
        RecordingSink sink = new RecordingSink();
        try (TermServer srv = new TermServer(mapAssets(Map.of()), sink)) {
            int port = srv.localPort();
            String token = extractToken(srv);

            byte[] initial = "boot-line\r\n".getBytes(StandardCharsets.UTF_8);
            srv.publishOutput(initial, 0, initial.length);
            check("boot-line\r\n".equals(srv.recentTextTail(64)), "tail before ws connect");

            try (Socket ws1 = connectWs(port, "/ws?token=" + token)) {
                InputStream in1 = new BufferedInputStream(ws1.getInputStream());
                OutputStream out1 = ws1.getOutputStream();
                String hdr1 = readHttpHeaders(in1);
                check(hdr1.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws1 upgraded");

                WsFrame replay = readWsFrame(in1);
                check(replay != null && replay.opcode == 2 && "boot-line\r\n".equals(replay.text()),
                    "ws1 receives scrollback replay");

                byte[] live = "hello-live".getBytes(StandardCharsets.UTF_8);
                srv.publishOutput(live, 0, live.length);
                WsFrame liveFrame = readWsFrame(in1);
                check(liveFrame != null && liveFrame.opcode == 2 && "hello-live".equals(liveFrame.text()),
                    "ws1 receives live frame");

                sendMaskedWsFrame(out1, 0x1, "\u0000ls -la\n".getBytes(StandardCharsets.UTF_8));
                check("ls -la\n".equals(sink.inputs.poll(3, TimeUnit.SECONDS)), "input forwarded");

                sendMaskedWsFrame(out1, 0x1, "\u0001120,40".getBytes(StandardCharsets.UTF_8));
                check("120x40".equals(sink.resizes.poll(3, TimeUnit.SECONDS)), "resize forwarded");

                sendMaskedWsFrame(out1, 0x1, "\u0001bad,size".getBytes(StandardCharsets.UTF_8));
                sendMaskedWsFrame(out1, 0x9, "ping!".getBytes(StandardCharsets.UTF_8));
                WsFrame pong = readWsFrame(in1);
                check(pong != null && pong.opcode == 0xA && "ping!".equals(pong.text()), "pong matches ping");
                check(sink.resizes.isEmpty(), "invalid resize ignored");

                // Reconnect with ws2: server closes ws1 and replays accumulated scrollback to ws2.
                try (Socket ws2 = connectWs(port, "/ws?token=" + token)) {
                    InputStream in2 = new BufferedInputStream(ws2.getInputStream());
                    String hdr2 = readHttpHeaders(in2);
                    check(hdr2.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws2 upgraded");

                    WsFrame replay2 = readWsFrame(in2);
                    check(replay2 != null && "boot-line\r\nhello-live".equals(replay2.text()),
                        "ws2 gets full scrollback");

                    // ws1 should observe EOF or reset promptly because ws2 replaced it.
                    boolean ws1Closed = false;
                    try {
                        ws1Closed = (readWsFrame(in1) == null);
                    } catch (IOException expected) {
                        ws1Closed = true;
                    }
                    check(ws1Closed, "ws1 closed on ws2 replacement");

                    srv.endOutput();
                    sendMaskedWsFrame(ws2.getOutputStream(), 0x1, "\u000180,24".getBytes(StandardCharsets.UTF_8));
                    sendMaskedWsFrame(ws2.getOutputStream(), 0x9, new byte[0]);
                    check(readWsFrame(in2).opcode == 0xA, "client remains connected through final resize");
                    srv.publishOutput(live, 0, live.length);
                    check("hello-live".equals(readWsFrame(in2).text()), "lossless tail after endOutput");
                    sendMaskedWsFrame(ws2.getOutputStream(), 0x8, new byte[0]);
                }
            }

            // Exceed 64 KiB scrollback cap and verify tail remains bounded and readable after close().
            byte[] block = new byte[40000];
            Arrays.fill(block, (byte) 'A');
            srv.publishOutput(block, 0, block.length);
            byte[] tailBlock = new byte[40000];
            Arrays.fill(tailBlock, (byte) 'B');
            tailBlock[tailBlock.length - 1] = 'Z';
            srv.publishOutput(tailBlock, 0, tailBlock.length);

            srv.close();
            srv.close(); // idempotent
            check(!srv.isOpen(), "server closed");

            byte[] postClose = "after-close".getBytes(StandardCharsets.UTF_8);
            srv.publishOutput(postClose, 0, postClose.length);
            String tail = srv.recentTextTail(12);
            check("Zafter-close".equals(tail), "scrollback tail survives close: " + tail);
        }
    }

    private static void testStalledWrite(boolean naturalExit) throws Exception {
        RecordingSink sink = new RecordingSink();
        TermServer srv = new TermServer(mapAssets(Map.of()), sink);
        Socket stalledWs = null;
        Socket idleHttp = null;
        try {
            int port = srv.localPort();
            String token = extractToken(srv);

            // Open an idle HTTP socket that never finishes sending headers.
            idleHttp = new Socket("127.0.0.1", port);
            idleHttp.setSoTimeout(3000);
            idleHttp.getOutputStream().write("GET /".getBytes(StandardCharsets.US_ASCII));
            idleHttp.getOutputStream().flush();

            // Open a WS client that never reads after handshake so server writes fill TCP buffers.
            stalledWs = connectWs(port, "/ws?token=" + token);
            stalledWs.setReceiveBufferSize(4096);
            String hdr = readHttpHeaders(stalledWs.getInputStream());
            check(hdr.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "stalled ws upgraded");

            CountDownLatch pumping = new CountDownLatch(1);
            CountDownLatch pumpFinished = new CountDownLatch(1);
            AtomicBoolean stopPump = new AtomicBoolean(false);
            AtomicLong inFlightStartNs = new AtomicLong(0L);
            byte[] chunk = new byte[65536];
            Arrays.fill(chunk, (byte) 'X');

            Thread writer = new Thread(() -> {
                pumping.countDown();
                // Loop until server.close() breaks the stalled socket.
                while (!stopPump.get() && srv.isOpen()) {
                    inFlightStartNs.set(System.nanoTime());
                    srv.publishOutput(chunk, 0, chunk.length);
                    inFlightStartNs.set(0L);
                }
                pumpFinished.countDown();
            }, "Test-StalledWriter");
            writer.setDaemon(true);
            writer.start();

            check(pumping.await(3, TimeUnit.SECONDS), "writer started");
            // Wait until a single publishOutput() call actually blocks inside the TCP send buffer.
            long blockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean observedBlockedWrite = false;
            while (System.nanoTime() < blockDeadline) {
                long started = inFlightStartNs.get();
                if (started != 0L && (System.nanoTime() - started) >= TimeUnit.MILLISECONDS.toNanos(30)) {
                    observedBlockedWrite = true;
                    break;
                }
                Thread.sleep(5);
            }
            check(observedBlockedWrite, "publishOutput blocked in stalled socket write");

            // close() must NOT block on WsConnection.writeLock even while publishOutput is writing.
            CountDownLatch closeDone = new CountDownLatch(1);
            Thread closer = new Thread(() -> {
                if (naturalExit) srv.endOutput();
                else srv.close();
                closeDone.countDown();
            }, "Test-Closer");
            closer.setDaemon(true);
            closer.start();

            check(closeDone.await(3, TimeUnit.SECONDS), "server.close() did not deadlock on blocked write");
            stopPump.set(true);
            check(pumpFinished.await(3, TimeUnit.SECONDS), "blocked publishOutput unblocked after close()");

            if (naturalExit) srv.close();
            // Idle non-WS HTTP socket must also have been closed by server.close().
            boolean idleClosed = false;
            try {
                idleClosed = (idleHttp.getInputStream().read() < 0);
            } catch (java.net.SocketTimeoutException timeout) {
                throw new AssertionError("idle connection left open", timeout);
            } catch (IOException expected) {
                idleClosed = true;
            }
            check(idleClosed, "idle HTTP socket closed on server.close()");
        } finally {
            srv.close();
            if (stalledWs != null) try { stalledWs.close(); } catch (IOException ignored) {}
            if (idleHttp != null) try { idleHttp.close(); } catch (IOException ignored) {}
        }
    }

    private static void testReplacementWsUnblocksStalledWrite() throws Exception {
        RecordingSink sink = new RecordingSink();
        try (TermServer srv = new TermServer(mapAssets(Map.of()), sink)) {
            int port = srv.localPort();
            String token = extractToken(srv);

            try (Socket ws1 = connectWs(port, "/ws?token=" + token)) {
                ws1.setReceiveBufferSize(4096);
                String hdr1 = readHttpHeaders(ws1.getInputStream());
                check(hdr1.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws1 upgraded");

                CountDownLatch writeEntered = new CountDownLatch(1);
                CountDownLatch writeReturned = new CountDownLatch(1);
                AtomicBoolean stopPump = new AtomicBoolean(false);
                AtomicLong inFlightStartNs = new AtomicLong(0L);
                byte[] chunk = new byte[65536];
                Arrays.fill(chunk, (byte) 'Y');

                Thread writer = new Thread(() -> {
                    writeEntered.countDown();
                    while (!stopPump.get() && srv.isOpen()) {
                        inFlightStartNs.set(System.nanoTime());
                        srv.publishOutput(chunk, 0, chunk.length);
                        inFlightStartNs.set(0L);
                    }
                    writeReturned.countDown();
                }, "Test-ReplaceWriter");
                writer.setDaemon(true);
                writer.start();

                check(writeEntered.await(3, TimeUnit.SECONDS), "writer started");
                long blockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                boolean observedBlockedWrite = false;
                while (System.nanoTime() < blockDeadline) {
                    long started = inFlightStartNs.get();
                    if (started != 0L && (System.nanoTime() - started) >= TimeUnit.MILLISECONDS.toNanos(30)) {
                        observedBlockedWrite = true;
                        break;
                    }
                    Thread.sleep(5);
                }
                check(observedBlockedWrite, "ws1 publishOutput blocked before replacement");

                // Connecting ws2 must not deadlock waiting for ws1's writeLock.
                try (Socket ws2 = connectWs(port, "/ws?token=" + token)) {
                    stopPump.set(true);
                    InputStream in2 = new BufferedInputStream(ws2.getInputStream());
                    String hdr2 = readHttpHeaders(in2);
                    check(hdr2.startsWith("HTTP/1.1 101 Switching Protocols\r\n"), "ws2 upgraded during ws1 write");
                    WsFrame first = readWsFrame(in2);
                    check(first != null && first.opcode == 2 && first.payload.length > 0, "ws2 receives scrollback");
                }
                srv.close();
                check(writeReturned.await(3, TimeUnit.SECONDS), "writer exited cleanly after replacement");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        testHttpAssetsAndAuth();
        testWsOriginAndTokenValidation();
        testScrollbackLiveOutputInputResizeAndReconnect();
        testStalledWrite(false);
        testStalledWrite(true);
        testReplacementWsUnblocksStalledWrite();
        System.out.println("TermServerTest: all " + passed + " checks passed");
    }
}
