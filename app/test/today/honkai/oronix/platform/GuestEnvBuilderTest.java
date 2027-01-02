package today.honkai.oronix.platform;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestConfigLogic.ResolvedGpuConfig;

public final class GuestEnvBuilderTest {
    private static final String PULSE = "tcp:127.0.0.1:4713";
    private static final String HW = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";
    private static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    private static final GuestLaunchSpec UNNAMED = spec(false, "", false);
    private static final Map<String, String> DEFAULTS = Map.of(
        "PATH", PATH, "HOME", "/root", "TMPDIR", "/tmp",
        "TERM", "xterm-256color",
        "SDL_JOYSTICK_DISABLE_UDEV", "1", "SDL_HINT_HIDAPI_LIBUSB", "0", "APPIMAGE_EXTRACT_AND_RUN", "1");
    private static int passed;

    private static GuestLaunchSpec spec(boolean fakeRoot, String username, boolean sdlHid, String... binds) {
        return GuestLaunchSpec.forSession("/rootfs", "/bin/sh", binds, fakeRoot, username, sdlHid,
            new GuestLaunchSpec.Endpoints(null, null, null, null));
    }

    private static void expect(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected <" + expected + ">, got <" + actual + ">");
        }
        passed++;
    }

    private static void testPulseServer() {
        for (int port : new int[] { -1, 0, 65536, 70000 }) {
            expect(null, GuestEnvBuilder.formatPulseServer(port));
        }
        expect("tcp:127.0.0.1:1", GuestEnvBuilder.formatPulseServer(1));
        expect(PULSE, GuestEnvBuilder.formatPulseServer(4713));
        expect("tcp:127.0.0.1:65535", GuestEnvBuilder.formatPulseServer(65535));
    }

    private static void testDisplay() {
        expect(":0", GuestEnvBuilder.parseXwaylandDisplay(":0\n"));
        expect(":42", GuestEnvBuilder.parseXwaylandDisplay(":42\r\n\n\r"));
        expect(":9999", GuestEnvBuilder.parseXwaylandDisplay(":9999"));
        expect(":0001", GuestEnvBuilder.parseXwaylandDisplay(":0001\r"));
        for (String raw : new String[] { null, "", "\r\n", "0\n", ":\n", ":0a\n", ":0.0", ":-1",
                ":12345\n", " :0", ":0 ", ":0\t", ":１", ":0\0", ":0\n1" }) {
            expect("", GuestEnvBuilder.parseXwaylandDisplay(raw));
        }
    }

    private static void testVkIcd() {
        expect("/", GuestEnvBuilder.parseVkIcd("/"));
        expect("/!~", GuestEnvBuilder.parseVkIcd("/!~\r"));
        expect(HW, GuestEnvBuilder.parseVkIcd(HW + "\r\n\n"));
        String longest = "/" + "a".repeat(1022);
        expect(longest, GuestEnvBuilder.parseVkIcd(longest + "\n"));
        for (String raw : new String[] { null, "", "\r\n", "relative.json", " /file", "/file ", "/a b",
                "/a\tb", "/a\nb", "/a\rb", "/a\0b", "/\u007f", "/文本", longest + "a", longest + "aa" }) {
            expect("", GuestEnvBuilder.parseVkIcd(raw));
        }

        expect("", GuestEnvBuilder.resolveSpawnVkIcd(null, true, true));
        expect("", GuestEnvBuilder.resolveSpawnVkIcd("relative.json", true, false));
        expect("", GuestEnvBuilder.resolveSpawnVkIcd("/bad path", false, true));
        expect("", GuestEnvBuilder.resolveSpawnVkIcd(HW, false, false));
        expect(HW, GuestEnvBuilder.resolveSpawnVkIcd(HW + "\n", false, true));
        expect(HW, GuestEnvBuilder.resolveSpawnVkIcd(HW, true, false));
        String lvp = "/run/lvp_icd.aarch64.json";
        for (String sw : new String[] { lvp, "/LVP.json", "/swrast", "/LVP_icd.json:/usr/SWRast_icd.json" }) {
            expect(sw, GuestEnvBuilder.resolveSpawnVkIcd(sw + "\n", false, false));
        }
        for (String mixed : new String[] { HW + ":" + lvp, lvp + ":" + HW }) {
            expect("", GuestEnvBuilder.resolveSpawnVkIcd(mixed, false, false));
            expect(mixed, GuestEnvBuilder.resolveSpawnVkIcd(mixed, false, true));
            expect(mixed, GuestEnvBuilder.resolveSpawnVkIcd(mixed, true, false));
        }
    }

    private static Map<String, String> entries(String[] envp) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String entry : envp) {
            int eq = entry.indexOf('=');
            if (eq <= 0 || out.put(entry.substring(0, eq), entry.substring(eq + 1)) != null) {
                throw new AssertionError("Invalid or duplicate entry " + entry);
            }
        }
        return out;
    }

    private static void testInitialEnv() {
        Map<String, String> host = new LinkedHashMap<>();
        for (String key : new String[] { "PATH", "HOME", "TMPDIR", "TMP", "TEMP", "TERM", "USER", "LOGNAME",
                "MESA_LOADER_DRIVER_OVERRIDE", "GALLIUM_DRIVER",
                "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "STANDALONE_SYSTEMSERVER_JARS",
                "LD_LIBRARY_PATH", "LD_FOO", "NIX_PATH", "NIX_CONFIG", "ANDROID_ROOT", "ANDROID_DATA" }) {
            host.put(key, "host");
        }
        Map<String, String> keep = Map.of("PATH_EXTRA", "keep", "TMPFILES", "keep", "ANDROID", "keep",
            "USER_FLAGS", "keep", "ORONIX_ALLOW_PTRACE_ATTACH", "1");
        host.putAll(keep);
        Map<String, String> expected = new LinkedHashMap<>(DEFAULTS);
        expected.putAll(keep);
        expect(expected, entries(GuestEnvBuilder.build(UNNAMED, host, "", "")));

        GuestLaunchSpec root = spec(true, "alice", false);
        expected.put("USER", "root");
        expected.put("LOGNAME", "root");
        expect(expected, entries(GuestEnvBuilder.build(root, host, "", "")));

        GuestLaunchSpec alice = spec(false, "alice", false);
        expected.put("HOME", "/home/alice");
        expected.put("USER", "alice");
        expected.put("LOGNAME", "alice");
        expect(expected, entries(GuestEnvBuilder.build(alice, host, "", "")));
    }

    private static void testToolPath() {
        String api = "/run/oronix/api-tools";
        String usb = "/run/oronix/usb-tools";
        GuestLaunchSpec neither = spec(false, null, false, "/host:" + api + "/sub", "/host:" + usb + "-extra:ro",
            "/host:" + api + ":RO", "/host:" + usb + ":rw:extra");
        expect(PATH, entries(GuestEnvBuilder.build(neither, null, "", "")).get("PATH"));
        for (String tool : new String[] { api, usb }) {
            GuestLaunchSpec single = spec(true, null, false, tool, "/other:" + tool + "/:ro");
            expect(PATH + ":" + tool, entries(GuestEnvBuilder.build(single, null, "", "")).get("PATH"));
        }
        GuestLaunchSpec both = spec(false, "alice", false, "/api:" + api + "///:ro", "/usb:" + usb + ":rw");
        expect(PATH + ":" + usb + ":" + api,
            entries(GuestEnvBuilder.build(both, Map.of("PATH", "/host"), "", "")).get("PATH"));
    }

    private static void testBuild() {
        Map<String, String> base = Map.of(
            "PATH", "/usr/bin:/bin", "TERM", "dumb", "XDG_RUNTIME_DIR", "/stale", "WAYLAND_DISPLAY", "old",
            "DISPLAY", ":99", "DBUS_SESSION_BUS_ADDRESS", "unix:path=/old/bus", "VK_DRIVER_FILES", "/old.json",
            "VK_ICD_FILENAMES", "/old.json", "SDL_JOYSTICK_DISABLE_UDEV", "custom0", "DISPLAY_EXTRA", "keep");

        // A. All optional bridges enabled, overwriting stale endpoints.
        GuestLaunchSpec session = GuestLaunchSpec.forSession("/rootfs", "/bin/sh",
            new String[]{"/rt:/run/user/0", "/wl:/run/user/0/wayland-0", "/cookie:/run/user/0/pulse-cookie"},
            false, "", false, new GuestLaunchSpec.Endpoints("wayland-0", PULSE, () -> "unix:path=/run/user/0/bus", null));
        Map<String, String> full = entries(GuestEnvBuilder.build(session, base, ":3", HW));
        expect(PATH, full.get("PATH"));
        expect("xterm-256color", full.get("TERM"));
        expect("/run/user/0", full.get("XDG_RUNTIME_DIR"));
        expect("wayland-0", full.get("WAYLAND_DISPLAY"));
        expect("custom0", full.get("SDL_JOYSTICK_DISABLE_UDEV"));
        expect("0", full.get("SDL_HINT_HIDAPI_LIBUSB"));
        expect("1", full.get("APPIMAGE_EXTRACT_AND_RUN"));
        expect(PULSE, full.get("PULSE_SERVER"));
        expect("/run/user/0/pulse-cookie", full.get("PULSE_COOKIE"));
        expect("pulse,null", full.get("ALSOFT_DRIVERS"));
        expect("unix:path=/run/user/0/bus", full.get("DBUS_SESSION_BUS_ADDRESS"));
        expect("1", full.get("NO_AT_BRIDGE"));
        expect("none", full.get("GTK_A11Y"));
        expect(":3", full.get("DISPLAY"));
        expect("1", full.get("_JAVA_AWT_WM_NONREPARENTING"));
        expect(HW, full.get("VK_DRIVER_FILES"));
        expect(HW, full.get("VK_ICD_FILENAMES"));

        // B. Disabled bridges clear stale endpoints, preserving inherited PulseAudio settings.
        Map<String, String> minimal = entries(GuestEnvBuilder.build(UNNAMED, base, "", ""));
        expect(DEFAULTS.size() + 1, minimal.size());
        expect("keep", minimal.get("DISPLAY_EXTRA"));
        expect("xterm-256color", minimal.get("TERM"));
        expect("1", minimal.get("APPIMAGE_EXTRACT_AND_RUN"));
        for (String key : new String[] { "PULSE_SERVER", "PULSE_COOKIE", "ALSOFT_DRIVERS", "DISPLAY", "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR",
                "_JAVA_AWT_WM_NONREPARENTING", "DBUS_SESSION_BUS_ADDRESS", "NO_AT_BRIDGE", "GTK_A11Y",
                "VK_DRIVER_FILES", "VK_ICD_FILENAMES" }) {
            expect(null, minimal.get(key));
        }
        Map<String, String> inherited = Map.of("PULSE_SERVER", "old", "PULSE_COOKIE", "cookie",
            "ALSOFT_DRIVERS", "alsa", "NO_AT_BRIDGE", "0", "GTK_A11Y", "atspi",
            "_JAVA_AWT_WM_NONREPARENTING", "0", "APPIMAGE_EXTRACT_AND_RUN", "0", "SDL_JOYSTICK_DISABLE_UDEV", "");
        Map<String, String> env = entries(GuestEnvBuilder.build(UNNAMED, inherited, null, null));
        inherited.forEach((key, value) -> expect(value, env.get(key)));

        // C. Null base and nullable arguments.
        expect(DEFAULTS, entries(GuestEnvBuilder.build(UNNAMED, null, null, null)));

        // D. Explicit defaults survive even when the corresponding bridges are active.
        Map<String, String> overrides = entries(GuestEnvBuilder.build(session, inherited, ":7", ""));
        expect(PULSE, overrides.get("PULSE_SERVER"));
        expect("/run/user/0/pulse-cookie", overrides.get("PULSE_COOKIE"));
        for (String key : new String[] { "ALSOFT_DRIVERS", "NO_AT_BRIDGE", "GTK_A11Y",
                "_JAVA_AWT_WM_NONREPARENTING", "APPIMAGE_EXTRACT_AND_RUN", "SDL_JOYSTICK_DISABLE_UDEV" }) {
            expect(inherited.get(key), overrides.get(key));
        }

        // E. The USB SDL HID setting supplies a default only.
        String usb = "SDL_HINT_HIDAPI_LIBUSB";
        for (boolean enabled : new boolean[] { false, true }) {
            GuestLaunchSpec hid = spec(true, null, enabled, "/rt:/run/user/0");
            expect(enabled ? "1" : "0", entries(GuestEnvBuilder.build(hid, null, "", "")).get(usb));
            String preset = enabled ? "0" : "1";
            expect(preset, entries(GuestEnvBuilder.build(hid, Map.of(usb, preset), "", "")).get(usb));
        }
    }

    private static void testEmptyEndpoints() {
        String[] binds = {"/rt:/run/user/0"};
        GuestLaunchSpec absent = spec(false, "", false, binds);
        ResolvedGpuConfig gpu = new ResolvedGpuConfig(HW, false, true, true, true, Map.of());
        Map<String, String> stale = Map.of("WAYLAND_DISPLAY", "old", "DBUS_SESSION_BUS_ADDRESS", "unix:path=/old");
        for (String bus : new String[] {"", "unix:path=/bad\0bus"}) {
            GuestLaunchSpec empty = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", binds, false, "", false,
                new GuestLaunchSpec.Endpoints("", "", () -> bus, null));
            expect(entries(GuestEnvBuilder.build(absent, null, "", "")),
                entries(GuestEnvBuilder.build(empty, stale, "", "")));
            expect(GuestEnvBuilder.buildDbusActivationEnv(absent, gpu, true, false, null),
                GuestEnvBuilder.buildDbusActivationEnv(empty, gpu, true, false, null));
        }
    }

    private static void testMinimalEnv() {
        GuestLaunchSpec unnamed = GuestLaunchSpec.forDirect("/rootfs", null, false, null);
        expect(Map.of("PATH", PATH, "HOME", "/root", "TMPDIR", "/tmp", "TERM", "xterm-256color"),
            entries(GuestEnvBuilder.buildMinimalEnv(unnamed, null, null)));

        GuestLaunchSpec root = GuestLaunchSpec.forDirect("/rootfs", new String[] {"/rt:/run/user/0"}, true, "alice");
        expect(Map.of("PATH", PATH, "HOME", "/root", "TMPDIR", "/tmp", "TERM", "xterm-256color",
                "USER", "root", "LOGNAME", "root", "XDG_RUNTIME_DIR", "/run/user/0"),
            entries(GuestEnvBuilder.buildMinimalEnv(root, "", Map.of())));

        String[] binds = {"/rt:/run/user/0:ro", "/api:/run/oronix/api-tools:ro", "/usb:/run/oronix/usb-tools:ro"};
        GuestLaunchSpec alice = GuestLaunchSpec.forDirect("/rootfs", binds, false, "alice");
        Map<String, String> extra = Map.of("TERM", "dumb", "EMPTY", "", "OPTIONS", "a=$HOME b=c");
        expect(Map.of("PATH", "/opt/custom:" + PATH + ":/run/oronix/usb-tools:/run/oronix/api-tools",
                "HOME", "/home/alice", "TMPDIR", "/tmp", "USER", "alice", "LOGNAME", "alice",
                "TERM", "dumb", "EMPTY", "", "OPTIONS", "a=$HOME b=c"),
            entries(GuestEnvBuilder.buildMinimalEnv(alice, "/opt/custom", extra)));

        expect(null, GuestEnvBuilder.buildMinimalEnv(null, null, null));
        expect(null, GuestEnvBuilder.buildMinimalEnv(GuestLaunchSpec.forDirect("", null, true, null), null, null));
        expect(null, GuestEnvBuilder.buildMinimalEnv(root, "/bad\0path", null));
        for (String key : new String[] {null, "", "bad=key", "bad\0key"}) {
            expect(null, GuestEnvBuilder.buildMinimalEnv(root, null, Collections.singletonMap(key, "value")));
        }
        for (String value : new String[] {null, "bad\0value"}) {
            expect(null, GuestEnvBuilder.buildMinimalEnv(root, null, Collections.singletonMap("KEY", value)));
        }
    }

    private static void testDbusActivationEnv() {
        String[] binds = {"/rt:/run/user/0", "/api:/run/oronix/api-tools:ro", "/usb:/run/oronix/usb-tools:ro",
            "/wl:/run/user/0/wayland-0", "/cookie:/run/user/0/pulse-cookie"};
        GuestLaunchSpec alice = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", binds, false, "alice", false,
            new GuestLaunchSpec.Endpoints("wayland-0", PULSE, () -> "unix:path=/run/user/0/bus", null));
        ResolvedGpuConfig gpu = new ResolvedGpuConfig(HW, false, true, true, true, Map.of("TU_DEBUG", "sysmem"));
        Map<String, String> env = GuestEnvBuilder.buildDbusActivationEnv(alice, gpu, true, true, null);
        expect("/run/user/0/bin:" + GuestConfigLogic.buildNixPathPrefix("/home/alice") + ":" + PATH
            + ":/run/oronix/usb-tools:/run/oronix/api-tools", env.get("PATH"));
        expect(GuestConfigLogic.buildGuestXdgDataDirs("/home/alice"), env.get("XDG_DATA_DIRS"));
        expect(GuestConfigLogic.buildGuestXdgConfigDirs(), env.get("XDG_CONFIG_DIRS"));
        expect("/run/user/0", env.get("XDG_RUNTIME_DIR"));
        expect("unix:path=/run/user/0/bus", env.get("DBUS_SESSION_BUS_ADDRESS"));
        expect("1", env.get("NO_AT_BRIDGE"));
        expect("none", env.get("GTK_A11Y"));
        expect("keyfile", env.get("GSETTINGS_BACKEND"));
        expect("/etc/ssl/certs/ca-certificates.crt", env.get("SSL_CERT_FILE"));
        expect(env.get("SSL_CERT_FILE"), env.get("NIX_SSL_CERT_FILE"));
        expect("1", env.get("SDL_JOYSTICK_DISABLE_UDEV"));
        expect("1", env.get("SDL_HINT_HIDAPI_LIBUSB"));
        expect("1", env.get("APPIMAGE_EXTRACT_AND_RUN"));
        expect("wayland-0", env.get("WAYLAND_DISPLAY"));
        expect(PULSE, env.get("PULSE_SERVER"));
        expect("/run/user/0/pulse-cookie", env.get("PULSE_COOKIE"));
        expect("pulse,null", env.get("ALSOFT_DRIVERS"));
        expect(HW, env.get("VK_DRIVER_FILES"));
        expect(HW, env.get("VK_ICD_FILENAMES"));
        expect("sysmem", env.get("TU_DEBUG"));
        expect("zink", env.get("MESA_LOADER_DRIVER_OVERRIDE"));
        expect("zink", env.get("GALLIUM_DRIVER"));
        expect(null, env.get("DISPLAY"));
        expect(null, env.get("LD_PRELOAD"));
        try {
            env.clear();
            throw new AssertionError("activation snapshot must be immutable");
        } catch (UnsupportedOperationException expected) {
            passed++;
        }

        for (boolean wayland : new boolean[] { true, false }) {
            GuestLaunchSpec partial = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", binds, false, "alice", false,
                new GuestLaunchSpec.Endpoints(wayland ? "wayland-0" : null, null, () -> "unix:path=/run/user/0/bus", null));
            Map<String, String> fallback = GuestEnvBuilder.buildDbusActivationEnv(partial, gpu, !wayland, false, null);
            expect(wayland ? "wayland-0" : null, fallback.get("WAYLAND_DISPLAY"));
            expect("0", fallback.get("SDL_HINT_HIDAPI_LIBUSB"));
            for (String key : new String[] { "PULSE_SERVER", "PULSE_COOKIE", "ALSOFT_DRIVERS", "VK_DRIVER_FILES",
                    "VK_ICD_FILENAMES", "TU_DEBUG", "MESA_LOADER_DRIVER_OVERRIDE", "GALLIUM_DRIVER", "LD_PRELOAD" }) {
                expect(null, fallback.get(key));
            }
        }

        Map<String, String> custom = GuestEnvBuilder.buildDbusActivationEnv(alice, gpu, true, false,
            "TEST_INSTANCE=old\nunset TEST_INSTANCE\nTEST_INSTANCE=active\nORONIX_DISABLE_ZINK_SHIM=1\n"
                + "LD_PRELOAD=/run/user/0/libother.so\n!VK_DRIVER_FILES\nunset GALLIUM_DRIVER\nBAD=bad\0value");
        expect("active", custom.get("TEST_INSTANCE"));
        expect("1", custom.get("ORONIX_DISABLE_ZINK_SHIM"));
        expect(null, custom.get("VK_DRIVER_FILES"));
        expect(HW, custom.get("VK_ICD_FILENAMES"));
        expect(null, custom.get("GALLIUM_DRIVER"));
        expect(null, custom.get("LD_PRELOAD"));
        expect(null, custom.get("BAD"));

        Map<String, String> explicitPreload = GuestEnvBuilder.buildDbusActivationEnv(alice, gpu, true, false,
            "LD_PRELOAD=/run/user/0/libother.so\nTEST_INSTANCE=active");
        expect("active", explicitPreload.get("TEST_INSTANCE"));
        expect(null, explicitPreload.get("LD_PRELOAD"));
    }

    private static void testValidation() {
        Map<String, String> valid = Map.of("文本", "🍉=文本", "EMPTY", "", "LANG", "C.UTF-8");
        Map<String, String> base = new LinkedHashMap<>(valid);
        base.put(null, "ignored");
        base.put("", "ignored");
        base.put("bad=key", "ignored");
        base.put("bad\0key", "ignored");
        base.put("missing", null);
        base.put("bad", "bad\0value");
        Map<String, String> original = new LinkedHashMap<>(base);
        Map<String, String> expected = new LinkedHashMap<>(DEFAULTS);
        expected.putAll(valid);
        String[] envp = GuestEnvBuilder.build(UNNAMED, base, "", "");
        expect(expected, entries(envp));
        expect(original, base);
        expect(null, GuestEnvBuilder.build(null, base, "", ""));
        expect(null, GuestEnvBuilder.build(spec(false, "guest", false), base, "", ""));
        GuestLaunchSpec bad = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", null, true, null, false,
            new GuestLaunchSpec.Endpoints(null, PULSE + "\0", null, null));
        expect(null, GuestEnvBuilder.build(bad, base, "", ""));
        expect(null, GuestEnvBuilder.build(UNNAMED, base, ":\0", ""));
        expect(null, GuestEnvBuilder.build(UNNAMED, base, "", "/bad\0path"));
    }

    public static void main(String[] args) {
        testPulseServer();
        testDisplay();
        testVkIcd();
        testInitialEnv();
        testToolPath();
        testBuild();
        testEmptyEndpoints();
        testMinimalEnv();
        testDbusActivationEnv();
        testValidation();
        System.out.println("GuestEnvBuilderTest: all " + passed + " checks passed");
    }
}
