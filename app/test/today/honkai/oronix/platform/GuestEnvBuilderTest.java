package today.honkai.oronix.platform;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class GuestEnvBuilderTest {
    private static final String PULSE = "tcp:127.0.0.1:4713";
    private static final String HW = "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json";
    private static final Map<String, String> DEFAULTS = Map.of(
        "TERM", "xterm-256color", "XDG_RUNTIME_DIR", "/run/user/0", "WAYLAND_DISPLAY", "wayland-0",
        "SDL_JOYSTICK_DISABLE_UDEV", "1", "SDL_HINT_HIDAPI_LIBUSB", "0", "APPIMAGE_EXTRACT_AND_RUN", "1");
    private static int passed;

    private static void expect(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected <" + expected + ">, got <" + actual + ">");
        }
        passed++;
    }

    private static void testRuntimeDir() {
        String suffix = ":/run/user/0";
        expect(null, GuestEnvBuilder.findRuntimeDir(null));
        expect(null, GuestEnvBuilder.findRuntimeDir(new String[0]));
        expect(null, GuestEnvBuilder.findRuntimeDir(new String[] {
            null, "", suffix, "/run/user/0", "/a:/run/user/00", "/b:/run/user/0/",
            "/c:/run/user/0:ro", "/d:/run/user/0:rw"
        }));
        expect("/first", GuestEnvBuilder.findRuntimeDir(new String[] {
            null, suffix, "/tools:/run/oronix/api-tools:ro", "/first" + suffix, "/second" + suffix
        }));
        expect("relative:host", GuestEnvBuilder.findRuntimeDir(new String[] { "relative:host" + suffix }));
        for (String host : new String[] { "a".repeat(4064), "文本".repeat(676) + "🍉🍉" }) {
            expect(host, GuestEnvBuilder.findRuntimeDir(new String[] { host + suffix }));
            expect(null, GuestEnvBuilder.findRuntimeDir(new String[] { host + "a" + suffix, "/next" + suffix }));
        }
    }

    private static void testPulseServer() {
        for (int port : new int[] { -1, 0, 65536, 70000 }) {
            expect("", GuestEnvBuilder.formatPulseServer(port, true));
        }
        expect("", GuestEnvBuilder.formatPulseServer(4713, false));
        expect("tcp:127.0.0.1:1", GuestEnvBuilder.formatPulseServer(1, true));
        expect(PULSE, GuestEnvBuilder.formatPulseServer(4713, true));
        expect("tcp:127.0.0.1:65535", GuestEnvBuilder.formatPulseServer(65535, true));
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

    private static void testBuild() {
        Map<String, String> base = Map.of(
            "PATH", "/usr/bin:/bin", "TERM", "dumb", "XDG_RUNTIME_DIR", "/stale", "WAYLAND_DISPLAY", "old",
            "DISPLAY", ":99", "DBUS_SESSION_BUS_ADDRESS", "unix:path=/old/bus", "VK_DRIVER_FILES", "/old.json",
            "VK_ICD_FILENAMES", "/old.json", "SDL_JOYSTICK_DISABLE_UDEV", "custom0", "DISPLAY_EXTRA", "keep");

        // A. All optional bridges enabled, overwriting stale endpoints.
        Map<String, String> full = entries(GuestEnvBuilder.build(base, PULSE, true, ":3", HW, false));
        expect("/usr/bin:/bin", full.get("PATH"));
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
        Map<String, String> minimal = entries(GuestEnvBuilder.build(base, "", false, "", "", false));
        expect(8, minimal.size());
        expect("keep", minimal.get("DISPLAY_EXTRA"));
        expect("xterm-256color", minimal.get("TERM"));
        expect("1", minimal.get("APPIMAGE_EXTRACT_AND_RUN"));
        for (String key : new String[] { "PULSE_SERVER", "PULSE_COOKIE", "ALSOFT_DRIVERS", "DISPLAY",
                "_JAVA_AWT_WM_NONREPARENTING", "DBUS_SESSION_BUS_ADDRESS", "NO_AT_BRIDGE", "GTK_A11Y",
                "VK_DRIVER_FILES", "VK_ICD_FILENAMES" }) {
            expect(null, minimal.get(key));
        }
        Map<String, String> inherited = Map.of("PULSE_SERVER", "old", "PULSE_COOKIE", "cookie",
            "ALSOFT_DRIVERS", "alsa", "NO_AT_BRIDGE", "0", "GTK_A11Y", "atspi",
            "_JAVA_AWT_WM_NONREPARENTING", "0", "APPIMAGE_EXTRACT_AND_RUN", "0", "SDL_JOYSTICK_DISABLE_UDEV", "");
        for (String disabled : new String[] { null, "" }) {
            Map<String, String> env = entries(GuestEnvBuilder.build(inherited, disabled, false, null, null, false));
            inherited.forEach((key, value) -> expect(value, env.get(key)));
        }

        // C. Null base and nullable arguments.
        expect(DEFAULTS, entries(GuestEnvBuilder.build(null, null, false, null, null, false)));

        // D. Explicit defaults survive even when the corresponding bridges are active.
        Map<String, String> overrides = entries(GuestEnvBuilder.build(inherited, PULSE, true, ":7", "", false));
        expect(PULSE, overrides.get("PULSE_SERVER"));
        expect("/run/user/0/pulse-cookie", overrides.get("PULSE_COOKIE"));
        for (String key : new String[] { "ALSOFT_DRIVERS", "NO_AT_BRIDGE", "GTK_A11Y",
                "_JAVA_AWT_WM_NONREPARENTING", "APPIMAGE_EXTRACT_AND_RUN", "SDL_JOYSTICK_DISABLE_UDEV" }) {
            expect(inherited.get(key), overrides.get(key));
        }

        // E. The USB SDL HID setting supplies a default only.
        String usb = "SDL_HINT_HIDAPI_LIBUSB";
        for (boolean enabled : new boolean[] { false, true }) {
            expect(enabled ? "1" : "0", entries(GuestEnvBuilder.build(null, "", false, "", "", enabled)).get(usb));
            String preset = enabled ? "0" : "1";
            expect(preset, entries(GuestEnvBuilder.build(Map.of(usb, preset), "", false, "", "", enabled)).get(usb));
        }
    }

    private static void testValidation() {
        Map<String, String> valid = Map.of("文本", "🍉=文本", "EMPTY", "", "LANG", "C.UTF-8",
            "PATH", "/usr/bin:/bin", "USER", "guest");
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
        String[] envp = GuestEnvBuilder.build(base, "", false, "", "", false);
        expect(expected, entries(envp));
        expect(original, base);
        expect(null, GuestEnvBuilder.build(base, PULSE + "\0", false, "", "", false));
        expect(null, GuestEnvBuilder.build(base, "", false, ":\0", "", false));
        expect(null, GuestEnvBuilder.build(base, "", false, "", "/bad\0path", false));
    }

    public static void main(String[] args) {
        testRuntimeDir();
        testPulseServer();
        testDisplay();
        testVkIcd();
        testBuild();
        testValidation();
        System.out.println("GuestEnvBuilderTest: all " + passed + " checks passed");
    }
}
