package today.honkai.oronix.platform;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.platform.GuestProcessLauncher.SpawnedProcess;

public final class PtyBridgeLaunchTest {
    private static final Context ctx = new Context();
    private static final Path tmp = Path.of(System.getProperty("oronix.test.dir"));
    private static final String root = tmp.resolve("root").toString();
    private static final Path rt = tmp.resolve("rt");
    private static final String[] binds = {rt + ":/run/user/0"};
    private static final Path bus = rt.resolve("bus");
    private static final Path usb = rt.resolve("usb-sdl-hid");
    private static final Path dma = rt.resolve("wl-dmabuf");
    private static final Path display = rt.resolve("xwayland-display");
    private static final Path icd = Path.of(root, "etc/oronix/vk-icd");
    private static final Path custom = icd.resolveSibling("vk-icd-custom");
    private static final String hw = "/gpu/freedreno_icd.json";
    private static final String address = "unix:path=/run/user/0/bus";
    private static final String shell = "/bin/bash";

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Map<String, String> env(String[] lines) {
        Map<String, String> result = new HashMap<>();
        for (String line : lines) {
            int eq = line.indexOf('=');
            if (eq > 0) result.put(line.substring(0, eq), line.substring(eq + 1));
        }
        return result;
    }

    private static void expect(Map<String, String> values, String key, String expected) {
        check(Objects.equals(expected, values.get(key)), key + " expected " + expected + ", got " + values.get(key));
    }

    private static Map<String, String> probe() {
        return env(GuestEnvProbe.buildLaunchEnv(root, binds));
    }

    // Make each symlink point at a valid input so following it would change the result.
    private static void rejectLinkAndDir(Path path, Path target, String key, String fallback) throws Exception {
        Files.createSymbolicLink(path, target);
        expect(probe(), key, fallback);
        Files.delete(path);
        Files.createDirectory(path);
        expect(probe(), key, fallback);
        Files.delete(path);
    }

    private static int listen() {
        int fd = PtyBridge.listenUnixSeqpacket(bus.toString());
        check(fd >= 0, "AF_UNIX listen failed " + fd);
        return fd;
    }

    private static void testFiles() throws Exception {
        // Both text hints are writerless FIFOs. Enable hardware ICDs so the gate cannot mask a bad read.
        Files.createFile(dma);
        long start = System.nanoTime();
        Map<String, String> result = probe();
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        check(elapsed < 1000, "writerless FIFO probe took " + elapsed + " ms");
        expect(result, "DISPLAY", null);
        expect(result, "VK_DRIVER_FILES", null);
        expect(result, "VK_ICD_FILENAMES", null);
        Files.delete(display);
        Files.delete(icd);

        int socket = listen();
        try {
            expect(probe(), "DBUS_SESSION_BUS_ADDRESS", address);
            Path target = Files.move(bus, tmp.resolve("socket"));
            Files.createFile(bus);
            expect(probe(), "DBUS_SESSION_BUS_ADDRESS", null);
            Files.delete(bus);
            rejectLinkAndDir(bus, target, "DBUS_SESSION_BUS_ADDRESS", null);
        } finally {
            PtyBridge.closeFd(socket);
        }

        Path xTarget = Files.writeString(tmp.resolve("x"), ":7\n");
        Path vkTarget = Files.writeString(tmp.resolve("vk"), hw + "\n");
        rejectLinkAndDir(display, xTarget, "DISPLAY", null);
        rejectLinkAndDir(icd, vkTarget, "VK_DRIVER_FILES", null);
        rejectLinkAndDir(usb, xTarget, "SDL_HINT_HIDAPI_LIBUSB", "0");

        // Oversized files would parse successfully if a reader silently truncated them.
        Files.writeString(display, ":7" + "\n".repeat(14));
        Files.writeString(icd, hw + "\n".repeat(1025 - hw.length()));
        result = probe();
        expect(result, "DISPLAY", null);
        expect(result, "VK_DRIVER_FILES", null);
        Files.writeString(display, ":7" + "\n".repeat(13));
        Files.writeString(icd, hw + "\n".repeat(1024 - hw.length()));
        Files.createFile(usb);
        result = probe();
        expect(result, "DISPLAY", ":7");
        expect(result, "VK_DRIVER_FILES", hw);
        expect(result, "SDL_HINT_HIDAPI_LIBUSB", "1");
        Files.delete(dma);
        Files.delete(display);
        Files.delete(usb);
        rejectLinkAndDir(dma, vkTarget, "VK_DRIVER_FILES", null);
        rejectLinkAndDir(custom, vkTarget, "VK_DRIVER_FILES", null);
        Files.createFile(custom);
        expect(env(GuestEnvProbe.buildLaunchEnv(root, new String[0])), "VK_DRIVER_FILES", hw);
        for (String invalid : new String[] {null, "root"}) {
            expect(env(GuestEnvProbe.buildLaunchEnv(invalid, binds)), "VK_DRIVER_FILES", null);
        }
        Files.delete(custom);
        Files.delete(icd);
        System.out.println("PASS Layer 2: AF_UNIX, marker types, size limits, writerless FIFOs (" + elapsed + " ms)");
    }

    private static String output(SpawnedProcess proc, String input, int exit) {
        check(proc != null, "launch failed");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int status;
        try {
            if (input != null) {
                byte[] data = input.getBytes(StandardCharsets.UTF_8);
                check(PtyBridge.writeFd(proc.fd, data, data.length) == data.length, "short PTY write");
            }
            byte[] buffer = new byte[4096];
            int n;
            while ((n = PtyBridge.readFd(proc.fd, buffer)) > 0) bytes.write(buffer, 0, n);
        } finally {
            PtyBridge.closeFd(proc.fd);
            status = PtyBridge.waitPid(proc.pid);
        }
        String text = bytes.toString(StandardCharsets.UTF_8).replace("\r", "");
        check(status == exit, "expected exit " + exit + ", got " + status + "\n" + text);
        return text;
    }

    private static Map<String, String> launchEnv(String[] mounts) {
        SpawnedProcess proc = GuestProcessLauncher.spawnPipe(ctx, root, shell, "exec /bin/env", mounts, true, null);
        return env(output(proc, null, 0).split("\n"));
    }

    private static void checkSession(Map<String, String> values, boolean full) {
        expect(values, "TERM", "xterm-256color");
        expect(values, "XDG_RUNTIME_DIR", "/run/user/0");
        expect(values, "WAYLAND_DISPLAY", "wayland-0");
        expect(values, "SDL_JOYSTICK_DISABLE_UDEV", "1");
        expect(values, "SDL_HINT_HIDAPI_LIBUSB", full ? "1" : "0");
        expect(values, "APPIMAGE_EXTRACT_AND_RUN", "0");
        expect(values, "PULSE_SERVER", full ? "tcp:127.0.0.1:4713" : null);
        expect(values, "PULSE_COOKIE", full ? "/run/user/0/pulse-cookie" : null);
        expect(values, "ALSOFT_DRIVERS", full ? "pulse,null" : null);
        expect(values, "DBUS_SESSION_BUS_ADDRESS", full ? address : null);
        expect(values, "NO_AT_BRIDGE", full ? "1" : null);
        expect(values, "GTK_A11Y", full ? "none" : null);
        expect(values, "DISPLAY", full ? ":7" : null);
        expect(values, "_JAVA_AWT_WM_NONREPARENTING", full ? "1" : null);
        expect(values, "VK_DRIVER_FILES", full ? hw : null);
        expect(values, "VK_ICD_FILENAMES", full ? hw : null);
    }

    private static void testSessions() throws Exception {
        Field port = PulseServer.class.getDeclaredField("listenPort");
        port.setAccessible(true);
        port.setInt(null, 0);
        checkSession(launchEnv(null), false);
        System.out.println("PASS 3A: maintenance pipe");

        int socket = listen();
        try {
            port.setInt(null, 4713);
            Files.writeString(display, ":7\r\n");
            Files.writeString(icd, hw + "\n");
            Files.createFile(dma);
            Files.createFile(usb);
            checkSession(launchEnv(binds), true);
            for (int slot : new int[] {128, 129}) {
                String[] mounts = new String[slot];
                for (int i = 0; i < slot - 1; i++) mounts[i] = tmp.resolve("bind") + ":/tmp/d" + i;
                mounts[slot - 1] = binds[0];
                checkSession(launchEnv(mounts), slot == 128);
            }
            System.out.println("PASS 3B: graphical pipe and runtime bind in slots 128/129");
        } finally {
            PtyBridge.closeFd(socket);
            port.setInt(null, 0);
        }
        for (Path path : List.of(bus, display, dma, usb)) Files.delete(path);
        // Keep the managed hardware ICD to exercise the live dmabuf gate.
        checkSession(launchEnv(binds), false);
        Files.delete(icd);
        System.out.println("PASS 3C: same instance after marker removal and port reset");
    }

    private static void testShellAndMounts() throws Exception {
        SpawnedProcess login = GuestProcessLauncher.spawnPty(ctx, root, shell, null, binds, true, null, 80, 24);
        String text = output(login, "shopt login_shell\nexit\n", 0);
        check(text.matches("(?s).*login_shell\\s+on\\b.*"), "PTY -l failed\n" + text);
        SpawnedProcess command = GuestProcessLauncher.spawnPty(ctx, root, shell,
            "shopt -q login_shell && [[ -t 1 ]] && echo PTY-$TERM-$WAYLAND_DISPLAY-$XDG_RUNTIME_DIR-$APPIMAGE_EXTRACT_AND_RUN",
            binds, true, null, 80, 24);
        check(output(command, null, 0).contains("PTY-xterm-256color-wayland-0-/run/user/0-0\n"), "PTY -lc env failed");
        SpawnedProcess pipe = GuestProcessLauncher.spawnPipe(ctx, root, shell,
            "shopt -q login_shell && [[ ! -t 1 ]] && exit 37", binds, true, null);
        output(pipe, null, 37);

        Path host = tmp.resolve("bind");
        Path file = host.resolve("written");
        Path marker = Files.writeString(host.resolve("source-marker"), "expected-bind-source\n");
        String read = "read -r marker < %s/source-marker && echo \"$marker\" && ";
        String write = "echo payload > /mnt/check/written";
        text = output(GuestProcessLauncher.spawnPipe(ctx, root, shell, String.format(read, "/mnt/check") + write,
            new String[] {host + ":/mnt/check:ro"}, true, null), null, 1);
        check(text.startsWith("expected-bind-source\n"), "wrong :ro bind source\n" + text);
        check(Files.notExists(file), ":ro bind allowed a write");
        output(GuestProcessLauncher.spawnPipe(ctx, root, shell, write,
            new String[] {host + ":/mnt/check:rw"}, true, null), null, 0);
        check(Files.readString(file).equals("payload\n"), "writable bind failed");
        Files.delete(file);

        String[] work = {host + ":/work:rw"};
        write = "echo payload > /work/written";
        text = output(GuestProcessLauncher.spawnPipe(ctx, root, shell, String.format(read, "/work") + write,
            work, false, null), null, 0);
        check(text.startsWith("expected-bind-source\n"), "wrong /work bind source\n" + text);
        Files.delete(marker);
        check(Files.readString(file).equals("payload\n"), "/work:rw failed");
        Files.delete(file);

        // Change only the generated -w /work pair for the negative control.
        String exe = JanuxBinary.path(ctx);
        List<String> argv = new ArrayList<>(Arrays.asList(
            JanuxArgvBuilder.build(exe, root, shell, write, work, false, null)));
        int index = argv.indexOf("/work");
        check(index > 0 && argv.get(index - 1).equals("-w"), "missing generated -w /work");
        argv.subList(index - 1, index + 1).clear();
        int[] pair = PtyBridge.spawnPipe(exe, argv.toArray(new String[0]), GuestEnvProbe.buildLaunchEnv(root, work));
        check(pair != null, "negative control launch failed");
        output(new SpawnedProcess(pair[0], pair[1]), null, 1);
        check(Files.notExists(file), "write succeeded without -w /work");
        System.out.println("PASS 3D: PTY -l/-lc, pipe exit 37, :ro/:rw and -w controls");
    }

    private static Map<String, String> launchFds() throws IOException {
        Map<String, String> fds = new TreeMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Path.of("/proc/self/fd"))) {
            for (Path entry : entries) {
                String target;
                try {
                    target = Files.readSymbolicLink(entry).toString();
                } catch (IOException ignored) {
                    continue;
                }
                if (target.equals("/dev/ptmx") || target.startsWith("/dev/pts/") || target.startsWith("pipe:[")) {
                    fds.put(entry.getFileName().toString(), target);
                }
            }
        }
        return fds;
    }

    private static void checkLaunchFds(Map<String, String> before, String context) throws IOException {
        Map<String, String> after = launchFds();
        check(after.equals(before), context + ": before=" + before + " after=" + after);
    }

    private static void reject(String label, String exe, String[] argv, String[] envp) throws IOException {
        Map<String, String> before = launchFds();
        check(PtyBridge.spawn(exe, argv, envp, 80, 24) == null, "PTY accepted " + label);
        checkLaunchFds(before, "PTY launch fds changed for " + label);
        check(PtyBridge.spawnPipe(exe, argv, envp) == null, "pipe accepted " + label);
        checkLaunchFds(before, "pipe launch fds changed for " + label);
    }

    private static void testJni() throws IOException {
        String exe = JanuxBinary.path(ctx);
        String[] argv = {exe};
        String[] envp = {"KEY=value"};
        String[] manyArgs = new String[1025];
        String[] manyVars = new String[4097];
        Arrays.fill(manyArgs, "arg");
        Arrays.fill(manyVars, "K=V");
        Map<String, String> before = launchFds();
        reject("null exe", null, argv, envp);
        reject("empty exe", "", argv, envp);
        reject("null argv", exe, null, envp);
        reject("empty argv", exe, new String[0], envp);
        reject("1025 args", exe, manyArgs, envp);
        reject("null arg", exe, new String[] {exe, null, "arg"}, envp);
        reject("empty argv[0]", exe, new String[] {"", "arg"}, envp);
        reject("null envp", exe, argv, null);
        reject("4097 variables", exe, argv, manyVars);
        reject("null variable", exe, argv, new String[] {"A=1", null, "B=2"});
        reject("empty entry", exe, argv, new String[] {""});
        reject("missing equals", exe, argv, new String[] {"A=1", "bad"});
        reject("empty key", exe, argv, new String[] {"=val"});
        checkLaunchFds(before, "launch fds changed across negative JNI calls");
        System.out.println("PASS 3E: 26 invalid JNI calls returned null, no exceptions, 0 launch fd leaks");
    }

    public static void main(String[] args) throws Exception {
        ctx.getApplicationInfo().nativeLibraryDir = System.getProperty("oronix.test.libdir");
        testFiles();
        testSessions();
        testShellAndMounts();
        testJni();
    }
}
