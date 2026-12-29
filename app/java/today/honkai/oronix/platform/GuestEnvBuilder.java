package today.honkai.oronix.platform;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import today.honkai.oronix.core.GuestConfigLogic;

/** Guest launch environment policy shared by PTY and pipe sessions. */
final class GuestEnvBuilder {
    private GuestEnvBuilder() {}

    static String findRuntimeDir(String[] preparedBinds) {
        if (preparedBinds == null) return null;
        String suffix = ":/run/user/0";
        for (String bind : preparedBinds) {
            if (bind == null || bind.length() <= suffix.length() || !bind.endsWith(suffix)) continue;
            String host = bind.substring(0, bind.length() - suffix.length());
            // Reserve space for marker names on the first matching bind.
            return host.getBytes(StandardCharsets.UTF_8).length + 32 <= 4096 ? host : null;
        }
        return null;
    }

    static String formatPulseServer(int pulsePort, boolean hasRuntimeDir) {
        return pulsePort > 0 && pulsePort <= 65535 && hasRuntimeDir ? "tcp:127.0.0.1:" + pulsePort : "";
    }

    private static String trimLineEndings(String raw) {
        if (raw == null) return "";
        int end = raw.length();
        while (end > 0 && (raw.charAt(end - 1) == '\n' || raw.charAt(end - 1) == '\r')) end--;
        return raw.substring(0, end);
    }

    static String parseXwaylandDisplay(String raw) {
        String display = trimLineEndings(raw);
        if (display.length() < 2 || display.length() > 5 || display.charAt(0) != ':') return "";
        for (int i = 1; i < display.length(); i++) {
            char c = display.charAt(i);
            if (c < '0' || c > '9') return "";
        }
        return display;
    }

    static String parseVkIcd(String raw) {
        String icd = trimLineEndings(raw);
        if (icd.isEmpty() || icd.length() >= 1024 || icd.charAt(0) != '/') return "";
        for (int i = 0; i < icd.length(); i++) {
            char c = icd.charAt(i);
            if (c < 0x21 || c > 0x7e) return "";
        }
        return icd;
    }

    static String resolveSpawnVkIcd(String rawVkIcd, boolean hasCustomMarker, boolean hasWlDmabuf) {
        String icd = parseVkIcd(rawVkIcd);
        if (icd.isEmpty()) return "";
        if (!hasCustomMarker && !hasWlDmabuf && !GuestConfigLogic.isSoftwareVkIcdSpec(icd)) return "";
        return icd;
    }

    private static boolean hasNul(String s) {
        return s != null && s.indexOf('\0') >= 0;
    }

    static String[] build(Map<String, String> baseEnv, String pulseServer, boolean hasSessionBus,
                          String xdisplay, String vkIcd, boolean hasUsbSdlHid) {
        if (hasNul(pulseServer) || hasNul(xdisplay) || hasNul(vkIcd)) return null;
        LinkedHashMap<String, String> env = new LinkedHashMap<>();
        if (baseEnv != null) {
            for (Map.Entry<String, String> entry : baseEnv.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (key == null || key.isEmpty() || key.indexOf('=') >= 0 || hasNul(key)
                        || value == null || hasNul(value)) continue;
                env.put(key, value);
            }
        }

        env.put("TERM", "xterm-256color");
        env.put("XDG_RUNTIME_DIR", "/run/user/0");
        env.put("WAYLAND_DISPLAY", "wayland-0");
        env.putIfAbsent("SDL_JOYSTICK_DISABLE_UDEV", "1");
        env.putIfAbsent("SDL_HINT_HIDAPI_LIBUSB", hasUsbSdlHid ? "1" : "0");
        env.putIfAbsent("APPIMAGE_EXTRACT_AND_RUN", "1");
        if (pulseServer != null && !pulseServer.isEmpty()) {
            env.put("PULSE_SERVER", pulseServer);
            env.put("PULSE_COOKIE", "/run/user/0/pulse-cookie");
            // Skip PipeWire probing in OpenAL Soft.
            env.putIfAbsent("ALSOFT_DRIVERS", "pulse,null");
        }
        if (hasSessionBus) {
            env.put("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/0/bus");
            // PortalBridge does not run org.a11y.Bus.
            env.putIfAbsent("NO_AT_BRIDGE", "1");
            env.putIfAbsent("GTK_A11Y", "none");
        } else {
            env.remove("DBUS_SESSION_BUS_ADDRESS");
        }
        if (xdisplay != null && !xdisplay.isEmpty()) {
            env.put("DISPLAY", xdisplay);
            // AWT needs this hint to handle resizes under xwayland-satellite.
            env.putIfAbsent("_JAVA_AWT_WM_NONREPARENTING", "1");
        } else {
            env.remove("DISPLAY");
        }
        if (vkIcd != null && !vkIcd.isEmpty()) {
            env.put("VK_DRIVER_FILES", vkIcd);
            env.put("VK_ICD_FILENAMES", vkIcd);
        } else {
            env.remove("VK_DRIVER_FILES");
            env.remove("VK_ICD_FILENAMES");
        }

        String[] envp = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> entry : env.entrySet()) {
            envp[i++] = entry.getKey() + "=" + entry.getValue();
        }
        return envp;
    }
}
