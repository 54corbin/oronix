package today.honkai.oronix.platform;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import today.honkai.oronix.PtyBridge;

public final class PtyBridgeLaunchTest {
    private static final Context ctx = new Context();
    private static final Path tmp = Path.of(System.getProperty("oronix.test.dir"));
    private static final String root = tmp.resolve("root").toString();
    private static final Path rt = tmp.resolve("rt");
    private static final String[] binds = {rt + ":/run/user/0"};
    private static final Path bus = rt.resolve("bus");
    private static final Path usb = rt.resolve("usb-sdl-hid");
    private static final Path dma = rt.resolve("wl-dmabuf");
    private static final Path icd = Path.of(root, "etc/oronix/vk-icd");
    private static final Path custom = icd.resolveSibling("vk-icd-custom");
    private static final String hw = "/gpu/freedreno_icd.json";
    private static final String address = "unix:path=/run/user/0/bus";
    private static final String shell = "/bin/bash";
    private static final GuestLaunchSpec.Endpoints empty = new GuestLaunchSpec.Endpoints(null, null, null, null);
    private static final String wlBind = tmp.resolve("wl") + ":/run/user/0/wayland-0";
    private static final String cookieBind = tmp.resolve("cookie") + ":/run/user/0/pulse-cookie";
    private static final GuestLaunchSpec.Endpoints graphical =
        new GuestLaunchSpec.Endpoints("wayland-0", null, null, null);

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
        return probe(root, binds);
    }

    private static Map<String, String> probe(String rootfs, String[] mounts) {
        GuestLaunchSpec spec = GuestLaunchSpec.forSession(rootfs, shell, mounts, true, null, false, empty);
        return env(GuestEnvProbe.buildLaunchEnv(spec));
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
        // Enable hardware ICDs so the gate cannot mask a read of the writerless vk-icd FIFO.
        Files.createFile(dma);
        long start = System.nanoTime();
        Map<String, String> result = probe();
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        check(elapsed < 1000, "writerless FIFO probe took " + elapsed + " ms");
        expect(result, "VK_DRIVER_FILES", null);
        expect(result, "VK_ICD_FILENAMES", null);
        Files.delete(icd);

        int socket = listen();
        try {
            // An arbitrary socket in a user directory does not grant Portal ownership.
            expect(probe(), "DBUS_SESSION_BUS_ADDRESS", null);
        } finally {
            PtyBridge.closeFd(socket);
            Files.delete(bus);
        }

        Path vkTarget = Files.writeString(tmp.resolve("vk"), hw + "\n");
        rejectLinkAndDir(icd, vkTarget, "VK_DRIVER_FILES", null);

        // The oversized file would parse successfully if the reader silently truncated it.
        Files.writeString(icd, hw + "\n".repeat(1025 - hw.length()));
        expect(probe(), "VK_DRIVER_FILES", null);
        Files.writeString(icd, hw + "\n".repeat(1024 - hw.length()));
        expect(probe(), "VK_DRIVER_FILES", hw);
        Files.delete(dma);
        rejectLinkAndDir(dma, vkTarget, "VK_DRIVER_FILES", null);
        rejectLinkAndDir(custom, vkTarget, "VK_DRIVER_FILES", null);
        Files.createFile(custom);
        expect(probe(root, new String[0]), "VK_DRIVER_FILES", hw);
        expect(probe("root", binds), "VK_DRIVER_FILES", null);
        GuestLaunchSpec missingRoot = GuestLaunchSpec.forSession(null, shell, binds, true, null, false, empty);
        check(GuestEnvProbe.buildLaunchEnv(missingRoot) == null, "probed an invalid spec");
        Files.delete(custom);
        Files.delete(icd);
        System.out.println("PASS Layer 2: AF_UNIX, marker types, vk-icd size limit and writerless FIFO (" + elapsed + " ms)");
    }

    private static GuestProcess pty(GuestLaunchSpec spec, String command, int cols, int rows) {
        Supplier<GuestProcess> launch = GuestProcessLauncher.preparePty(ctx, spec, command, cols, rows);
        return launch == null ? null : launch.get();
    }

    private static GuestProcess pipe(GuestLaunchSpec spec, String command) {
        Supplier<GuestProcess> launch = GuestProcessLauncher.preparePipe(ctx, spec, command);
        return launch == null ? null : launch.get();
    }

    private static String output(GuestProcess proc, String input, int exit) {
        check(proc != null, "launch failed");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int status;
        try {
            if (input != null) {
                byte[] data = input.getBytes(StandardCharsets.UTF_8);
                check(proc.write(data) == data.length, "short PTY write");
            }
            byte[] buffer = new byte[4096];
            int n;
            while ((n = proc.read(buffer)) > 0) bytes.write(buffer, 0, n);
        } finally {
            proc.finishOutput();
            status = PtyBridge.exitCodeOf(proc.awaitExit());
        }
        String text = bytes.toString(StandardCharsets.UTF_8).replace("\r", "");
        check(status == exit, "expected exit " + exit + ", got " + status + "\n" + text);
        return text;
    }

    private static Map<String, String> pipeEnv(GuestLaunchSpec spec) {
        GuestProcess proc = pipe(spec,
            "printf 'UID=%s\\nCWD=' \"$UID\" && pwd -P && exec /bin/env");
        return env(output(proc, null, 0).split("\n"));
    }

    private static void checkIdentity(Map<String, String> values, String uid, String user, String home, String cwd) {
        expect(values, "UID", uid);
        expect(values, "USER", user);
        expect(values, "LOGNAME", user);
        expect(values, "HOME", home);
        expect(values, "CWD", cwd);
        expect(values, "TMPDIR", "/tmp");
        for (String key : List.of("ANDROID_ROOT", "LD_LIBRARY_PATH", "NIX_PATH", "BOOTCLASSPATH")) {
            expect(values, key, null);
        }
    }

    private static void checkDisplay(Map<String, String> values, String display) {
        expect(values, "DISPLAY", display);
        expect(values, "_JAVA_AWT_WM_NONREPARENTING", display == null ? null : "1");
    }

    private static Map<String, String> checkSession(GuestLaunchSpec spec, boolean full) {
        Map<String, String> values = pipeEnv(spec);
        expect(values, "TERM", "xterm-256color");
        expect(values, "XDG_RUNTIME_DIR", spec.runtimeHostDir == null ? null : "/run/user/0");
        expect(values, "WAYLAND_DISPLAY", full ? "wayland-0" : null);
        expect(values, "MESA_LOADER_DRIVER_OVERRIDE", null);
        expect(values, "GALLIUM_DRIVER", null);
        expect(values, "SDL_JOYSTICK_DISABLE_UDEV", "1");
        expect(values, "SDL_HINT_HIDAPI_LIBUSB", full ? "1" : "0");
        expect(values, "APPIMAGE_EXTRACT_AND_RUN", "0");
        expect(values, "PULSE_SERVER", full ? "tcp:127.0.0.1:4713" : null);
        expect(values, "PULSE_COOKIE", full ? "/run/user/0/pulse-cookie" : null);
        expect(values, "ALSOFT_DRIVERS", full ? "pulse,null" : null);
        expect(values, "DBUS_SESSION_BUS_ADDRESS", full ? address : null);
        expect(values, "NO_AT_BRIDGE", full ? "1" : null);
        expect(values, "GTK_A11Y", full ? "none" : null);
        checkDisplay(values, full ? ":7" : null);
        expect(values, "VK_DRIVER_FILES", full ? hw : null);
        expect(values, "VK_ICD_FILENAMES", full ? hw : null);
        return values;
    }

    private static void testSessions() throws Exception {
        GuestLaunchSpec maintenance = GuestLaunchSpec.forStandalone(root, shell, null);
        Map<String, String> initial = pipeEnv(maintenance);
        for (String key : List.of("XDG_RUNTIME_DIR", "WAYLAND_DISPLAY", "PULSE_SERVER", "PULSE_COOKIE",
                "DISPLAY", "DBUS_SESSION_BUS_ADDRESS", "SDL_HINT_HIDAPI_LIBUSB", "APPIMAGE_EXTRACT_AND_RUN")) {
            expect(initial, key, null);
        }
        checkIdentity(initial, "0", "root", "/root", "/");
        check(Files.isRegularFile(Path.of(root, "tmp/.janux-sysv/dirgen")), "missing state fallback without /dev/shm");
        System.out.println("PASS 3A: maintenance pipe, fake root identity and host environment filtering");

        GuestLaunchSpec noHid = GuestLaunchSpec.forSession(root, shell, binds, true, null, false, empty);
        Path legacy = Files.writeString(rt.resolve("xwayland-display"), ":98\n");
        int socket = listen();
        try {
            Files.writeString(icd, hw + "\n");
            Files.createFile(dma);
            AtomicReference<String> display = new AtomicReference<>(":7");
            AtomicReference<String> portal = new AtomicReference<>(address);
            GuestLaunchSpec.Endpoints active = new GuestLaunchSpec.Endpoints(
                "wayland-0", "tcp:127.0.0.1:4713", portal::get, display::get);
            String rwRuntime = rt + ":/run/user/0:rw";
            Path first = tmp.resolve("bind");
            String[] roFirst = {first + ":/run/user/0:ro", rwRuntime, wlBind, cookieBind};
            checkSession(GuestLaunchSpec.forSession(root, shell, roFirst, true, null, true, active), false);
            check(Files.notExists(first.resolve(".sysv")), "state written into read-only runtime");
            check(Files.notExists(rt.resolve(".sysv")), "state written into shadowed runtime");

            GuestLaunchSpec live = GuestLaunchSpec.forSession(root, shell, new String[] {rwRuntime, wlBind, cookieBind},
                true, null, true, active);
            checkSession(live, true);
            expect(pipeEnv(GuestLaunchSpec.forStandalone(root, shell, binds)), "VK_DRIVER_FILES", null);
            check(Files.isRegularFile(rt.resolve(".sysv/dirgen")), "missing state in writable runtime");
            Files.createFile(usb);
            try {
                Map<String, String> values = pipeEnv(noHid);
                expect(values, "SDL_HINT_HIDAPI_LIBUSB", "0");
                expect(values, "WAYLAND_DISPLAY", null);
                expect(values, "PULSE_SERVER", null);
                expect(values, "PULSE_COOKIE", null);
                expect(values, "DBUS_SESSION_BUS_ADDRESS", null);
                checkDisplay(values, null);
            } finally {
                Files.delete(usb);
            }
            display.set(":8");
            portal.set(null);
            Map<String, String> changed = pipeEnv(live);
            checkDisplay(changed, ":8");
            expect(changed, "DBUS_SESSION_BUS_ADDRESS", null);
            portal.set(address);
            for (String invalid : new String[] {null, "", ":12345", "bad"}) {
                display.set(invalid);
                checkDisplay(pipeEnv(live), null);
            }
            System.out.println("PASS 3B.1: :rw runtime state, :ro precedence, dynamic displaySource, legacy file ignored");

            for (int slot : new int[] {128, 129}) {
                String[] mounts = new String[slot];
                for (int i = 0; i < slot - 1; i++) mounts[i] = tmp.resolve("bind") + ":/tmp/d" + i;
                mounts[0] = wlBind;
                mounts[1] = cookieBind;
                mounts[slot - 1] = binds[0];
                display.set(":7");
                GuestLaunchSpec spec = GuestLaunchSpec.forSession(root, shell, mounts, true, null, true, active);
                checkSession(spec, slot == 128);
                GuestProcess pty = pty(spec,
                    "printf '%s %s\\n' \"${DISPLAY-<unset>}\" \"${_JAVA_AWT_WM_NONREPARENTING-<unset>}\"", 80, 24);
                String expected = slot == 128 ? ":7 1\n" : "<unset> <unset>\n";
                String actual = output(pty, null, 0);
                check(expected.equals(actual), "PTY display at slot " + slot + " expected " + expected + "got " + actual);
            }
            expect(pipeEnv(noHid), "SDL_HINT_HIDAPI_LIBUSB", "0");
            System.out.println("PASS 3B.2: stale USB marker ignored, SDL HID toggled, PTY and pipe runtime bind slots 128/129");
        } finally {
            PtyBridge.closeFd(socket);
        }
        for (Path path : List.of(bus, legacy, dma)) Files.delete(path);
        // Keep the managed hardware ICD to exercise the live dmabuf gate.
        checkSession(noHid, false);
        Files.delete(icd);
        System.out.println("PASS 3C: session without endpoints after marker removal");
    }

    private static void checkDirect(GuestLaunchSpec spec, String prependPath, Map<String, String> extra) {
        GuestProcess dump = GuestProcessLauncher.spawnDirectPipe(ctx, spec, new String[] {"/bin/env"}, prependPath, extra);
        Map<String, String> values = env(output(dump, null, 0).split("\n"));
        if (prependPath != null) check(values.get("PATH").startsWith(prependPath + ":"), "missing PATH prefix");
        extra.forEach((key, value) -> expect(values, key, value));
        expect(values, "XDG_RUNTIME_DIR", "/run/user/0");
        expect(values, "WAYLAND_DISPLAY", extra.get("WAYLAND_DISPLAY"));
        for (String key : List.of("DISPLAY", "VK_DRIVER_FILES", "VK_ICD_FILENAMES", "MESA_LOADER_DRIVER_OVERRIDE",
                "GALLIUM_DRIVER", "ORONIX_DISABLE_ZINK_SHIM", "LD_PRELOAD", "APPIMAGE_EXTRACT_AND_RUN")) {
            expect(values, key, null);
        }
        String text = output(GuestProcessLauncher.spawnDirectPipe(ctx, spec,
            new String[] {"/bin/policy", "--zink-child"}, prependPath, extra), null, 0);
        check(text.startsWith("PRELOAD=<unset>|ZINK=0x0|"), "direct launch ran a profile or loaded Zink\n" + text);
    }

    private static void testDirectDaemonAndShim() throws IOException {
        Path poison = Files.createDirectories(Path.of(root, "etc/profile.d")).resolve("poison.sh");
        Files.writeString(poison, "echo login-profile\n");
        Path profile = Files.writeString(Path.of(root, "etc/profile"), ". /etc/profile.d/poison.sh\n");
        Files.createFile(dma);
        Files.writeString(icd, hw + "\n");
        try {
            GuestLaunchSpec direct = GuestLaunchSpec.forDirect(root, binds, true, null);
            checkDirect(direct, "/opt/custom", Map.of("XDG_DATA_DIRS", "/custom/share"));
            checkDirect(direct, null, Map.of("WAYLAND_DISPLAY", "wayland-0", "RUST_LOG", "info"));

            GuestLaunchSpec login = GuestLaunchSpec.forSession(root, shell, new String[]{binds[0], wlBind},
                true, null, false, graphical);
            String text = output(pipe(login,
                "unset LD_PRELOAD; exec /bin/policy --zink-child"), null, 0);
            check(text.startsWith("login-profile\nPRELOAD=/run/user/0/libzinkkopper.so|ZINK=0x5a1c|"),
                "graphical login missed profile or Zink constructor\n" + text);
        } finally {
            for (Path path : List.of(profile, poison, dma, icd)) Files.delete(path);
        }
        System.out.println("PASS 3J: direct daemons skip login profiles and Zink, graphical login restores Zink");
    }

    private static void testNonRootHome() throws IOException {
        String uid = Files.getAttribute(tmp, "unix:uid").toString();
        GuestLaunchSpec unnamed = GuestLaunchSpec.forSession(root, shell, null, false, "", false, empty);
        checkIdentity(pipeEnv(unnamed), uid, null, "/root", "/");

        GuestLaunchSpec alice = GuestLaunchSpec.forSession(root, shell, null, false, "alice", false, empty);
        String home = "/home/alice";
        checkIdentity(pipeEnv(alice), uid, "alice", home, "/");
        Path dir = Files.createDirectories(Path.of(root, home));
        checkIdentity(pipeEnv(alice), uid, "alice", home, home);
        if (!uid.equals("0")) {
            var original = Files.getPosixFilePermissions(dir);
            try {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rw-------"));
                checkIdentity(pipeEnv(alice), uid, "alice", home, "/");
            } finally {
                Files.setPosixFilePermissions(dir, original);
            }
        }
        System.out.println("PASS 3G: non-root identity, home directory and cwd fallback");
    }

    private static void testShellAndMounts() throws Exception {
        GuestLaunchSpec spec = GuestLaunchSpec.forSession(root, shell, new String[]{binds[0], wlBind},
            true, null, true, graphical);
        GuestProcess login = pty(spec, null, 80, 24);
        String text = output(login, "shopt login_shell\nexit\n", 0);
        check(text.matches("(?s).*login_shell\\s+on\\b.*"), "PTY -l failed\n" + text);
        GuestProcess command = pty(spec,
            "shopt -q login_shell && [[ -t 1 ]] && echo PTY-$TERM-$WAYLAND_DISPLAY-$XDG_RUNTIME_DIR"
                + "-$APPIMAGE_EXTRACT_AND_RUN-$SDL_HINT_HIDAPI_LIBUSB", 80, 24);
        check(output(command, null, 0).contains("PTY-xterm-256color-wayland-0-/run/user/0-0-1\n"), "PTY -lc env failed");
        GuestProcess pipe = pipe(spec,
            "shopt -q login_shell && [[ ! -t 1 ]] && exit 37");
        output(pipe, null, 37);

        Path host = tmp.resolve("bind");
        Path file = host.resolve("written");
        Path marker = Files.writeString(host.resolve("source-marker"), "expected-bind-source\n");
        String read = "read -r marker < %s/source-marker && echo \"$marker\" && ";
        String write = "echo payload > /mnt/check/written";
        GuestLaunchSpec ro = GuestLaunchSpec.forSession(root, shell, new String[] {host + ":/mnt/check:ro"}, true, null, false, empty);
        text = output(pipe(ro, String.format(read, "/mnt/check") + write), null, 1);
        check(text.startsWith("expected-bind-source\n"), "wrong :ro bind source\n" + text);
        check(Files.notExists(file), ":ro bind allowed a write");
        GuestLaunchSpec rw = GuestLaunchSpec.forSession(root, shell, new String[] {host + ":/mnt/check:rw"}, true, null, false, empty);
        output(pipe(rw, write), null, 0);
        check(Files.readString(file).equals("payload\n"), "writable bind failed");
        Files.delete(file);

        GuestLaunchSpec work = GuestLaunchSpec.forSession(root, shell, new String[] {host + ":/work:rw"}, false, null, false, empty);
        write = "echo payload > /work/written";
        text = output(pipe(work, String.format(read, "/work") + write), null, 0);
        check(text.startsWith("expected-bind-source\n"), "wrong /work bind source\n" + text);
        Files.delete(marker);
        check(Files.readString(file).equals("payload\n"), "/work:rw failed");
        Files.delete(file);

        // Change only the generated -w /work pair for the negative control.
        String exe = JanuxBinary.path(ctx);
        List<String> argv = new ArrayList<>(Arrays.asList(JanuxArgvBuilder.build(exe, work, write)));
        int index = argv.indexOf("/work");
        check(index > 0 && argv.get(index - 1).equals("-w"), "missing generated -w /work");
        argv.subList(index - 1, index + 1).clear();
        int[] pair = PtyBridge.spawnPipe(exe, argv.toArray(new String[0]), GuestEnvProbe.buildLaunchEnv(work));
        check(pair != null, "negative control launch failed");
        output(GuestProcess.adopt(pair), null, 1);
        check(Files.notExists(file), "write succeeded without -w /work");
        System.out.println("PASS 3D: PTY -l/-lc, pipe exit 37, :ro/:rw and -w controls");
    }

    private static void testToolPath() throws IOException {
        String base = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
        GuestLaunchSpec unbound = GuestLaunchSpec.forSession(root, shell, null, false, null, false, empty);
        String text = output(pipe(unbound,
            "exec /bin/bash -c '! shopt -q login_shell && echo \"$PATH\"'"), null, 0);
        check(text.equals(base + "\n"), "unexpected unbound PATH\n" + text);

        for (String name : List.of("api", "usb")) {
            Path dir = Files.createDirectory(tmp.resolve(name + "-tools"));
            Path tool = Files.writeString(dir.resolve(name + "-probe"), "#!/bin/bash\necho " + name + "-ok\n");
            check(tool.toFile().setExecutable(true), "chmod failed for " + tool);
        }
        String[] mounts = {tmp.resolve("api-tools") + ":/run/oronix/api-tools/:ro",
                           tmp.resolve("usb-tools") + ":/run/oronix/usb-tools:ro"};
        GuestLaunchSpec bound = GuestLaunchSpec.forSession(root, shell, mounts, false, null, false, empty);
        text = output(pipe(bound,
            "exec /bin/bash -c '! shopt -q login_shell && echo \"$PATH\" && usb-probe && api-probe'"), null, 0);
        check(text.equals(base + ":/run/oronix/usb-tools:/run/oronix/api-tools\nusb-ok\napi-ok\n"),
            "unexpected tool PATH or probe output\n" + text);
        System.out.println("PASS 3F: non-login PATH and USB/API tool execution");
    }

    private static void testBinfmt() throws IOException {
        Path nixBin = Files.createDirectories(Path.of(root, "run/current-system/sw/bin"));
        String probe = "#!/bin/bash\nprintf '<%s>\\n' \"$0\" \"$@\"\n";
        Path pathBox64 = Files.writeString(Path.of(root, "tmp/box64"), probe);
        Path nixBox64 = Files.writeString(nixBin.resolve("box64"), probe);
        check(pathBox64.toFile().setExecutable(true) && nixBox64.toFile().setExecutable(true), "binfmt chmod failed");

        GuestLaunchSpec spec = GuestLaunchSpec.forSession(root, shell, null, true, null, false, empty);
        output(pipe(spec,
            "/bin/policy --emit-foreign /tmp/i386 /tmp/x86_64"), null, 0);

        String i386Out = output(pipe(spec,
            "export PATH=/tmp && exec /bin/policy --exec-foreign /tmp/i386 'two words' ''"), null, 0);
        check("ENOEXEC_OK\n".equals(i386Out), "expected ENOEXEC for unmapped i386, got\n" + i386Out);

        String arch = System.getProperty("os.arch", "");
        if ("aarch64".equals(arch) || "arm64".equals(arch)) {
            String pathOut = output(pipe(spec,
                "export PATH=/tmp && exec /bin/policy --exec-foreign /tmp/x86_64 'two words' ''"), null, 0);
            check("</tmp/box64>\n</tmp/x86_64>\n<two words>\n<>\n".equals(pathOut),
                "unexpected x86_64 PATH binfmt argv\n" + pathOut);
            String fallbackOut = output(pipe(spec,
                "export PATH=/bin && exec /bin/policy --exec-foreign /tmp/x86_64 'two words' ''"), null, 0);
            check("</run/current-system/sw/bin/box64>\n</tmp/x86_64>\n<two words>\n<>\n".equals(fallbackOut),
                "unexpected x86_64 fallback binfmt argv\n" + fallbackOut);
            System.out.println("PASS 3I: x86_64 Box64 PATH/fallback dispatch and i386 ENOEXEC");
        } else {
            String nativeOut = output(pipe(spec,
                "export PATH=/tmp && exec /bin/policy --print-args native"), null, 0);
            check("--print-args|native\n".equals(nativeOut), "native x86_64 hijacked\n" + nativeOut);
            System.out.println("PASS 3I: unmapped i386 ENOEXEC and native x86_64 bypass");
        }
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
        GuestLaunchSpec nulBind = GuestLaunchSpec.forSession(root, shell, new String[] {"/bad\0bind"}, true, null, false, empty);
        GuestLaunchSpec reserved = GuestLaunchSpec.forSession(root, shell, binds, false, "guest", false,
            new GuestLaunchSpec.Endpoints(null, null, null,
                () -> { throw new AssertionError("display read for invalid user"); }));
        GuestLaunchSpec direct = GuestLaunchSpec.forDirect(root, binds, true, null);
        for (GuestLaunchSpec spec : new GuestLaunchSpec[] {null, nulBind, reserved, direct}) {
            check(pty(spec, null, 80, 24) == null, "PTY accepted invalid spec");
            checkLaunchFds(before, "PTY launch fds changed for invalid spec");
            check(pipe(spec, "true") == null, "pipe accepted invalid spec");
            checkLaunchFds(before, "pipe launch fds changed for invalid spec");
        }
        check(GuestProcessLauncher.spawnDirectPipe(ctx, direct, new String[0], null, null) == null,
            "direct pipe accepted empty argv");
        check(GuestProcessLauncher.spawnDirectPipe(ctx, direct, new String[] {"/bin/env"}, null,
            Map.of("bad=key", "value")) == null, "direct pipe accepted invalid environment");
        checkLaunchFds(before, "direct pipe launch fds changed for invalid inputs");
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
        System.out.println("PASS 3E: 10 invalid launches and 26 invalid JNI calls returned null, 0 launch fd leaks");
    }

    private static void testRuntimePathAndPrecedence() throws IOException {
        Path relDir = Files.createDirectory(tmp.resolve("rel-rt"));
        Files.writeString(relDir.resolve("tag"), "rel-ok\n");
        Files.createFile(relDir.resolve("wl-dmabuf"));
        Files.writeString(icd, hw + "\n");
        try {
            String relSpec = Path.of("").toAbsolutePath().relativize(relDir) + ":/run/user/0:rw";
            check(!relSpec.startsWith("/"), "expected relative runtime spec: " + relSpec);
            for (boolean fakeRoot : new boolean[] {true, false}) {
                GuestLaunchSpec spec = GuestLaunchSpec.forSession(root, shell, new String[] {relSpec},
                    fakeRoot, fakeRoot ? null : "alice", false, empty);
                String text = output(pipe(spec,
                    "read -r t < /run/user/0/tag && printf '%s|%s\\n' \"$t\" \"${VK_DRIVER_FILES-<unset>}\""), null, 0);
                check(("rel-ok|" + hw + "\n").equals(text),
                    "relative runtime failed (fakeRoot=" + fakeRoot + "): " + text);
                check(Files.isRegularFile(relDir.resolve(".sysv/dirgen")),
                    "relative runtime state missing (fakeRoot=" + fakeRoot + ")");
            }

            Path first = Files.createDirectory(tmp.resolve("dup-first"));
            Path second = Files.createDirectory(tmp.resolve("dup-second"));
            Path sub = Files.createDirectory(tmp.resolve("dup-sub"));
            Files.writeString(first.resolve("tag"), "first\n");
            Files.createFile(first.resolve("wl-dmabuf"));
            Files.writeString(second.resolve("tag"), "second\n");
            Files.writeString(sub.resolve("child"), "child\n");
            String[] dupMounts = {
                first + ":/run/user/0:rw",
                second + ":/run/user/0:rw",
                sub + ":/run/user/0/sub:ro"
            };
            GuestLaunchSpec nonRootDup = GuestLaunchSpec.forSession(root, shell, dupMounts, false, "alice", false, empty);
            String dupOut = output(pipe(nonRootDup,
                "read -r a < /run/user/0/tag && cd /run/user/0 && read -r b < tag"
                    + " && read -r c < /run/user/0/sub/child"
                    + " && printf '%s|%s|%s|%s\\n' \"$a\" \"$b\" \"$c\" \"${VK_DRIVER_FILES-<unset>}\""), null, 0);
            check(("first|first|child|" + hw + "\n").equals(dupOut),
                "non-root duplicate runtime diverged: " + dupOut);
            check(Files.isRegularFile(first.resolve(".sysv/dirgen")), "missing state in winning non-root runtime");
            check(Files.notExists(second.resolve(".sysv")), "shadowed non-root runtime received state");

            Path roFirst = Files.createDirectory(tmp.resolve("dup-ro-first"));
            Files.writeString(roFirst.resolve("tag"), "ro-first\n");
            Files.createFile(roFirst.resolve("wl-dmabuf"));
            String[] roDupMounts = {roFirst + ":/run/user/0:ro", second + ":/run/user/0:rw"};
            GuestLaunchSpec nonRootRoDup = GuestLaunchSpec.forSession(root, shell, roDupMounts, false, "alice", false, empty);
            String roOut = output(pipe(nonRootRoDup,
                "read -r a < /run/user/0/tag && ! (echo x > /run/user/0/blocked) 2>/dev/null"
                    + " && printf '%s|%s\\n' \"$a\" \"${VK_DRIVER_FILES-<unset>}\""), null, 0);
            check("ro-first|<unset>\n".equals(roOut), "non-root :ro duplicate runtime diverged: " + roOut);
            check(Files.notExists(roFirst.resolve(".sysv")), "state written into non-root :ro runtime");
            check(Files.notExists(second.resolve(".sysv")), "state written into shadowed runtime after :ro");
        } finally {
            Files.deleteIfExists(icd);
        }
        System.out.println("PASS 3H: relative runtime bind and non-root duplicate runtime precedence");
    }

    // Wait for the actual blocking JNI call, not merely task submission.
    private static void awaitIo(CompletableFuture<Thread> worker, String method) throws Exception {
        Thread thread = worker.get(2, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.isNativeMethod() && frame.getClassName().equals(PtyBridge.class.getName())
                        && frame.getMethodName().equals(method)) return;
            }
            Thread.yield();
        }
        throw new AssertionError("worker did not reach " + method);
    }

    private static void testProcessLifetime() throws Exception {
        GuestLaunchSpec spec = GuestLaunchSpec.forSession(root, shell, binds, true, null, false, empty);
        Map<String, String> before = launchFds();
        byte[] buf = new byte[256];

        // Force the exit-before-reader order. The direct child must already be reaped.
        try (GuestProcess fast = pty(spec, "printf tail; exit 37", 80, 24)) {
            check(fast.awaitExit() == 37 && fast.awaitExit() == 37, "lost fast exit");
            check(!fast.requestStop(), "accepted stop after reap");
            check(Files.notExists(Path.of("/proc/" + fast.pid())), "unreaped PTY child");
            check("tail".equals(output(fast, null, 37)), "lost PTY tail after wait");
            check(fast.write(new byte[]{1}) < 0 && fast.read(buf) < 0, "I/O on released PTY");
        }

        // Conversely, EOF cannot disable cancellation of a still running child.
        try (GuestProcess silent = pipe(spec,
                "trap 'exit 37' TERM; exec 1>&- 2>&-; while :; do :; done")) {
            check(silent.read(buf) <= 0, "expected EOF before exit");
            silent.finishOutput();
            check(silent.requestStop(), "cannot stop silent child");
            silent.awaitCompletion();
            check(silent.awaitExit() == 37, "TERM trap exit lost after EOF");
        }

        try (GuestProcess app = pipe(spec,
                "trap 'printf last-part; exit 37' TERM; printf R; while :; do :; done")) {
            check(app.read(buf) == 1 && buf[0] == 'R', "trap was not ready");
            CompletableFuture<Long> observer = CompletableFuture.supplyAsync(app::awaitExit);
            check(app.requestStop() && !app.requestStop(), "duplicate stop accepted");
            check("last-part".equals(output(app, null, 37)), "lost TERM handler output");
            check(observer.get(2, TimeUnit.SECONDS) == 37, "observers disagree on exit");
        }

        try (GuestProcess normal = pipe(spec, "exit 137")) {
            check(normal.awaitExit() == 137, "exit 137 mistaken for SIGKILL");
        }
        try (GuestProcess term = pty(spec,
                "trap '' TERM; printf R; read -r value", 80, 24)) {
            check(term.read(buf) == 1, "PTY did not reach read");
            term.resize(132, 42);
            CompletableFuture<Integer> read = CompletableFuture.supplyAsync(() -> term.read(buf));
            check(term.requestStop(), "cannot stop blocked PTY");
            long status = term.awaitExit();
            check(PtyBridge.exitCodeOf(status) == 137 && PtyBridge.wasSignaled(status), "lost SIGKILL");
            check(read.get(2, TimeUnit.SECONDS) <= 0, "blocked PTY did not wake");
        }

        // The launcher exits first. Its background child writes only after
        // the host has delivered exit and consumed the initial output.
        try (GuestProcess gui = pipe(spec,
                "(read -r go < /tmp/log-release; printf late) & printf first; exit 0")) {
            check(gui.awaitExit() == 0, "background launcher failed");
            ByteArrayOutputStream log = new ByteArrayOutputStream();
            int n;
            while ((n = gui.read(buf)) > 0) log.write(buf, 0, n);
            check("first".equals(log.toString(StandardCharsets.UTF_8)), "missing launcher output");
            Files.writeString(Path.of(root, "tmp/log-release"), "go\n");
            gui.drainInherited(buf, count -> log.write(buf, 0, count));
            check("firstlate".equals(log.toString(StandardCharsets.UTF_8)), "background pipe closed early");
        }

        // A second background writer keeps the inherited stream open until
        // after the instance has cancelled its log reader.
        try (GuestProcess gui = pipe(spec, "(read -r go < /tmp/log-release) & exit 0")) {
            check(gui.awaitExit() == 0, "launcher did not exit");
            CompletableFuture<Thread> worker = new CompletableFuture<>();
            CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> {
                worker.complete(Thread.currentThread());
                try {
                    gui.drainInherited(buf, count -> {});
                } finally {
                    gui.finishOutput();
                }
            });
            try {
                awaitIo(worker, "readProcess");
                gui.cancelOutput();
                reader.get(2, TimeUnit.SECONDS);
                gui.awaitCompletion();
            } finally {
                Files.writeString(Path.of(root, "tmp/log-release"), "go\n");
            }
        }

        try (GuestProcess blocked = pty(spec, "trap '' TERM; printf R; while :; do :; done", 80, 24)) {
            check(blocked.read(buf) == 1, "PTY writer not ready");
            CompletableFuture<Thread> worker = new CompletableFuture<>();
            CompletableFuture<Integer> writer = CompletableFuture.supplyAsync(() -> {
                worker.complete(Thread.currentThread());
                return blocked.write(new byte[4 * 1024 * 1024]);
            });
            awaitIo(worker, "writeProcess");
            check(blocked.requestStop(), "cannot stop with write in flight");
            check(writer.get(2, TimeUnit.SECONDS) < 0, "PTY write did not unblock");
            blocked.awaitExit();
        }

        // A failed post-fork initializer must roll back even before setsid.
        GuestProcess rollback = pty(spec, "read -r value", 80, 24);
        try (rollback) {
            throw new IOException("setup");
        } catch (IOException expected) {
            check("setup".equals(expected.getMessage()), "unexpected setup failure");
        }
        check(Files.notExists(Path.of("/proc/" + rollback.pid())), "rollback leaked child");
        checkLaunchFds(before, "managed guest lifecycle");
        System.out.println("PASS 3K: PTY and pipe exit/EOF orders, cancellation, signals, rollback and FD balance");
    }

    private static GuestProcess daemon(String script) {
        GuestProcess child = GuestProcessLauncher.spawnDirectPipe(ctx,
            GuestLaunchSpec.forDirect(root, binds, true, null),
            new String[] {shell, "-c", script}, null, null);
        check(child != null, "direct daemon launch failed");
        return child;
    }

    private static void testDaemonReaders() throws Exception {
        Map<String, String> before = launchFds();
        // A descendant retains stdout. Wait for the launcher before starting
        // the reader, with a UTF-8 code point split at its buffer boundary.
        try (GuestProcess child = daemon("(read -r go < /tmp/log-release) & "
                + "printf '%2047s界\\n\\nlast' A; exit 42")) {
            try {
                check(child.awaitExit() == 42, "lost daemon exit");
                List<String> lines = new ArrayList<>();
                child.readLines(lines::add);
                check(lines.equals(List.of("A界", "last")), "corrupt daemon log " + lines);
                child.awaitCompletion();
                check(!child.requestStop(), "signal admitted after daemon exit");
            } finally {
                Files.writeString(Path.of(root, "tmp/log-release"), "go\n");
            }
        }

        // Teardown needs the reader as well as the real wait status. Block
        // inside the callback so the order does not depend on scheduling.
        try (GuestProcess child = daemon("trap 'exit 38' TERM; echo ready; while :; do :; done")) {
            CompletableFuture<Void> seen = new CompletableFuture<>();
            CompletableFuture<Void> release = new CompletableFuture<>();
            CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> child.readLines(line -> {
                seen.complete(null);
                release.join();
            }));
            try {
                seen.get(2, TimeUnit.SECONDS);
                check(child.requestStop(), "cannot stop daemon during output");
                check(child.awaitExit() == 38, "daemon stop lost TERM exit");
                new TeardownCheck(child::awaitCompletion).waitsFor(() -> release.complete(null),
                    "teardown skipped active reader");
                reader.get(2, TimeUnit.SECONDS);
            } finally {
                release.complete(null);
            }
        }

        // A failed readiness handler must release I/O and stop a child that
        // would otherwise wait forever for a client.
        try (GuestProcess child = daemon("trap 'exit 39' TERM; echo ready; while :; do :; done")) {
            try {
                child.readLines(line -> { throw new IllegalStateException("reader failed"); });
                throw new AssertionError("reader failure swallowed");
            } catch (IllegalStateException expected) {
                check("reader failed".equals(expected.getMessage()), "wrong reader failure");
            }
            child.awaitCompletion();
            check(child.awaitExit() == 39, "reader rollback lost exit status");
        }

        // Native choosers cap diagnostics, drain beyond pipe capacity and
        // remain cancellable after both output streams close.
        GuestLaunchSpec spec = GuestLaunchSpec.forSession(root, shell, binds, true, null, false, empty);
        try (GuestProcess child = pipe(spec, "trap 'exit 40' TERM; printf 'prefix%131072s' x >&2; "
                + "exec 1>&- 2>&-; while :; do :; done")) {
            check("prefix".equals(child.readText(6)), "helper output limit");
            check(!child.hasExited(), "helper EOF reported as exit");
            CompletableFuture<Boolean> cancel = CompletableFuture.supplyAsync(child::requestStop);
            boolean concurrent = child.requestStop();
            check(cancel.get(2, TimeUnit.SECONDS) != concurrent, "expected one accepted revocation");
            child.awaitCompletion();
            check(child.awaitExit() == 40 && !child.requestStop(), "helper lost or repeated stop");
        }
        checkLaunchFds(before, "managed daemon and chooser readers");
        System.out.println("PASS: daemon drain, reader rollback, EOF-first helper cancellation and FD balance");
    }

    private static void testVttyLifetime() throws Exception {
        Map<String, String> before = launchFds();
        Path daemon = Path.of(root, "run/oronix/usb-tools/oronix-usb-serial");
        Files.createDirectories(daemon.getParent());
        Files.writeString(daemon, "#!/bin/bash\n"
            + "printf '%s\\n' \"$$\" > /tmp/log-release\n"
            + "exec >&- 2>&-\nread -r go < /tmp/log-release\n");
        Files.setPosixFilePermissions(daemon, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path dir = Files.createDirectory(tmp.resolve("vtty"));
        Path ctl = dir.resolve("ctl"), data = dir.resolve("data");
        VttySupervisor server = new VttySupervisor(ctx, "host-vtty", Path.of(root).toFile(), dir.toFile(), binds);
        int second;
        try {
            check(!server.startAndAwait(0), "vtty ready without sockets");
            int first = server.activePid();
            check(first > 0 && Files.readString(Path.of(root, "tmp/log-release")).trim().equals("" + first),
                "vtty did not launch");
            int control = PtyBridge.listenUnixSeqpacket(ctl.toString());
            int stream = PtyBridge.listenUnixSeqpacket(data.toString());
            try {
                check(control >= 0 && stream >= 0 && server.startAndAwait(0), "vtty sockets not recognized");
            } finally {
                if (control >= 0) PtyBridge.closeFd(control);
                if (stream >= 0) PtyBridge.closeFd(stream);
            }
            long paused = server.markStopping();
            server.stopIfGeneration(paused);
            check(Files.notExists(Path.of("/proc/" + first)) && Files.notExists(ctl) && Files.notExists(data),
                "pause did not reap vtty and clean sockets");
            check(!server.restartIfAllowed(0), "vtty reused old sockets");
            second = server.activePid();
            check(second > 0 && Files.readString(Path.of(root, "tmp/log-release")).trim().equals("" + second),
                "vtty did not resume");
            server.stopIfGeneration(paused);
            check(server.activePid() == second, "late pause stopped replacement vtty");
        } finally {
            server.close();
        }
        check(!server.restartIfAllowed(0) && server.activePid() < 0 && Files.notExists(Path.of("/proc/" + second)),
            "vtty survived permanent close");
        checkLaunchFds(before, "vtty supervisor");
        System.out.println("PASS: vtty readiness, pause, resume, stale pause and permanent close");
    }

    private static void testXwaylandLifetime() throws Exception {
        Map<String, String> before = launchFds();
        Path satellite = Path.of(root, "bin/xwayland-satellite");
        Files.createFile(Path.of(root, "bin/Xwayland"));
        // Publish readiness via the final unterminated log line, then keep running
        // with both log descriptors closed. No actual display server is needed.
        Files.writeString(satellite, "#!/bin/bash\n"
            + "printf 'Connected to Xwayland on :48'\n"
            + "exec >&- 2>&-\nread -r go < /tmp/log-release\n");
        Files.setPosixFilePermissions(satellite, PosixFilePermissions.fromString("rwxr-xr-x"));
        long[] generation = {1};
        WaylandSession session = new WaylandSession(WaylandSession.Binding.BUILTIN,
            () -> true, () -> generation[0], () -> generation[0]);
        XwaylandSupervisor server = new XwaylandSupervisor(ctx, "host-xwl", Path.of(root).toFile(),
            true, null, rt.toFile(), binds, session);
        int last;
        try {
            check(server.ensureReady(1, () -> true), "satellite did not become ready after EOF");
            int first = server.activePid();
            check(first > 0 && ":48".equals(server.display()), "lost live satellite on EOF");
            check(server.ensureReady(1, () -> true), "missing socket did not trigger replacement");
            int second = server.activePid();
            check(second > 0 && second != first && Files.notExists(Path.of("/proc/" + first)),
                "replaced satellite not reaped");
            generation[0] = 2;
            server.markUserStoppedBeforeWaylandRestart();
            check(server.display() == null && !server.ensureReady(1, () -> true), "stale X11 display");
            check(server.ensureReady(2, () -> true), "satellite did not follow compositor restart");
            last = server.activePid();
            check(last > 0 && last != second && Files.notExists(Path.of("/proc/" + second)),
                "old compositor retained a satellite");
        } finally {
            server.close();
        }
        check(Files.notExists(Path.of("/proc/" + last)) && !server.ensureReady(2, () -> true),
            "closed satellite leaked or restarted");
        checkLaunchFds(before, "Xwayland supervisor");
        System.out.println("PASS: Xwayland EOF, socket loss, compositor replacement and teardown");
    }

    public static void main(String[] args) throws Exception {
        ctx.getApplicationInfo().nativeLibraryDir = System.getProperty("oronix.test.libdir");
        testFiles();
        testSessions();
        testShellAndMounts();
        testJni();
        testToolPath();
        testNonRootHome();
        testRuntimePathAndPrecedence();
        testBinfmt();
        testDirectDaemonAndShim();
        testProcessLifetime();
        testXwaylandLifetime();
        testVttyLifetime();
        testDaemonReaders();
        Map<String, String> before = launchFds();
        TerminalSessionTest.run(GuestLaunchSpec.forSession(root, shell, binds, true, null, false, empty));
        checkLaunchFds(before, "terminal and GUI managers");
    }
}
