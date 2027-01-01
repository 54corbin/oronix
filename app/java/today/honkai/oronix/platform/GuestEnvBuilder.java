package today.honkai.oronix.platform;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import today.honkai.oronix.core.GuestConfigLogic;

/** Guest launch environment policy shared by PTY and pipe sessions. */
final class GuestEnvBuilder {
    private GuestEnvBuilder() {}

    static String formatPulseServer(int pulsePort) {
        return pulsePort > 0 && pulsePort <= 65535 ? "tcp:127.0.0.1:" + pulsePort : null;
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

    private static boolean validEntry(String key, String value) {
        return key != null && !key.isEmpty() && key.indexOf('=') < 0 && !hasNul(key)
            && value != null && !hasNul(value);
    }

    private static boolean isHostVariable(String key) {
        return key.startsWith("LD_") || key.startsWith("NIX_") || key.startsWith("ANDROID_")
            || key.equals("MESA_LOADER_DRIVER_OVERRIDE") || key.equals("GALLIUM_DRIVER")
            || key.equals("PATH") || key.equals("HOME") || key.equals("TMPDIR") || key.equals("TMP")
            || key.equals("TEMP") || key.equals("USER") || key.equals("LOGNAME")
            || key.equals("BOOTCLASSPATH") || key.equals("DEX2OATBOOTCLASSPATH")
            || key.equals("SYSTEMSERVERCLASSPATH") || key.equals("STANDALONE_SYSTEMSERVER_JARS");
    }

    private static String standardGuestPath(GuestLaunchSpec spec) {
        String path = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
        if (spec.hasUsbTools) path += ":" + GuestConfigLogic.USB_TOOLS_GUEST_DIR;
        if (spec.hasApiTools) path += ":" + GuestConfigLogic.API_TOOLS_GUEST_DIR;
        return path;
    }

    private static void putBaseEnv(Map<String, String> env, GuestLaunchSpec spec, String path) {
        env.put("PATH", path);
        env.put("HOME", spec.homePath);
        env.put("TMPDIR", "/tmp");
        env.put("TERM", "xterm-256color");
        String user = spec.fakeRoot ? "root" : spec.effectiveUsername;
        if (!user.isEmpty()) {
            env.put("USER", user);
            env.put("LOGNAME", user);
        }
    }

    static String[] buildMinimalEnv(GuestLaunchSpec spec, String prependPath, Map<String, String> extraEnv) {
        if (spec == null || !spec.valid || hasNul(prependPath)) return null;
        LinkedHashMap<String, String> env = new LinkedHashMap<>();
        String prefix = prependPath == null || prependPath.isEmpty() ? "" : prependPath + ":";
        putBaseEnv(env, spec, prefix + standardGuestPath(spec));
        if (spec.runtimeHostDir != null) env.put("XDG_RUNTIME_DIR", GuestLaunchSpec.RUNTIME_GUEST_DIR);
        if (extraEnv != null) {
            for (Map.Entry<String, String> entry : extraEnv.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (!validEntry(key, value)) return null;
                env.put(key, value);
            }
        }
        return serialize(env);
    }

    private static void putSessionEnv(Map<String, String> env, GuestLaunchSpec spec, boolean usbSdlHid) {
        if (spec.runtimeHostDir != null) env.put("XDG_RUNTIME_DIR", GuestLaunchSpec.RUNTIME_GUEST_DIR);
        else env.remove("XDG_RUNTIME_DIR");
        GuestLaunchSpec.Endpoints endpoints = spec.runtimeHostDir == null ? null : spec.endpoints;
        if (endpoints != null && endpoints.waylandDisplay != null) env.put("WAYLAND_DISPLAY", endpoints.waylandDisplay);
        else env.remove("WAYLAND_DISPLAY");
        env.putIfAbsent("SDL_JOYSTICK_DISABLE_UDEV", "1");
        env.putIfAbsent("SDL_HINT_HIDAPI_LIBUSB", usbSdlHid ? "1" : "0");
        env.putIfAbsent("APPIMAGE_EXTRACT_AND_RUN", "1");
        if (endpoints != null && endpoints.pulseServer != null) {
            env.put("PULSE_SERVER", endpoints.pulseServer);
            env.put("PULSE_COOKIE", GuestLaunchSpec.RUNTIME_GUEST_DIR + "/pulse-cookie");
            // Skip PipeWire probing in OpenAL Soft.
            env.putIfAbsent("ALSOFT_DRIVERS", "pulse,null");
        }
        String busAddress = endpoints == null || endpoints.busSource == null ? null : endpoints.busSource.get();
        if (busAddress != null && !busAddress.isEmpty() && !hasNul(busAddress)) {
            env.put("DBUS_SESSION_BUS_ADDRESS", busAddress);
            // PortalBridge does not run org.a11y.Bus.
            env.putIfAbsent("NO_AT_BRIDGE", "1");
            env.putIfAbsent("GTK_A11Y", "none");
        } else {
            env.remove("DBUS_SESSION_BUS_ADDRESS");
        }
    }

    /**
     * Startup snapshot for services activated by the bus. Never exports {@code LD_PRELOAD} (the exec
     * hook handles GPU shim restoration). {@code UpdateActivationEnvironment} only adds/overwrites keys,
     * so {@code !KEY}/{@code unset KEY} removes snapshot keys but cannot unset base variables inherited
     * from {@code dbus-daemon}'s own minimal environment.
     */
    static Map<String, String> buildDbusActivationEnv(GuestLaunchSpec spec, GuestConfigLogic.ResolvedGpuConfig gpuConfig,
                                                      boolean hasWlDmabuf, boolean usbSdlHid, String extraEnv) {
        if (spec == null || !spec.valid || spec.endpoints == null || spec.runtimeHostDir == null) return Collections.emptyMap();
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", GuestLaunchSpec.RUNTIME_GUEST_DIR + "/bin:" + GuestConfigLogic.buildNixPathPrefix(spec.homePath)
            + ":" + standardGuestPath(spec));
        env.put("XDG_DATA_DIRS", GuestConfigLogic.buildGuestXdgDataDirs(spec.homePath));
        env.put("XDG_CONFIG_DIRS", GuestConfigLogic.buildGuestXdgConfigDirs());
        putSessionEnv(env, spec, usbSdlHid);
        env.put("GSETTINGS_BACKEND", "keyfile");
        env.put("SSL_CERT_FILE", "/etc/ssl/certs/ca-certificates.crt");
        env.put("NIX_SSL_CERT_FILE", "/etc/ssl/certs/ca-certificates.crt");
        env.putAll(GuestConfigLogic.buildGpuActivationEnv(gpuConfig, spec.endpoints.waylandDisplay != null && hasWlDmabuf));
        GuestConfigLogic.applyInstanceEnvDirectives(env, extraEnv);
        env.remove("LD_PRELOAD");
        env.entrySet().removeIf(e -> !validEntry(e.getKey(), e.getValue()));
        return Collections.unmodifiableMap(env);
    }

    static String[] build(GuestLaunchSpec spec, Map<String, String> baseEnv, String xdisplay, String vkIcd) {
        if (spec == null || !spec.valid || hasNul(xdisplay) || hasNul(vkIcd)) return null;
        LinkedHashMap<String, String> env = new LinkedHashMap<>();
        if (baseEnv != null) {
            for (Map.Entry<String, String> entry : baseEnv.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (!validEntry(key, value) || isHostVariable(key)) continue;
                env.put(key, value);
            }
        }

        putBaseEnv(env, spec, standardGuestPath(spec));
        putSessionEnv(env, spec, spec.usbSdlHid);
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

        return serialize(env);
    }

    private static String[] serialize(Map<String, String> env) {
        String[] envp = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> entry : env.entrySet()) {
            envp[i++] = entry.getKey() + "=" + entry.getValue();
        }
        return envp;
    }
}
