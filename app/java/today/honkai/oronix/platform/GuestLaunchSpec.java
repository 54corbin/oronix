package today.honkai.oronix.platform;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import today.honkai.oronix.core.GuestConfigLogic;

/** Fixed inputs shared by argv and envp, with live Portal and Xwayland sources. */
public final class GuestLaunchSpec {
    private static final int MAX_RO_WRITABLES = 128;
    static final String RUNTIME_GUEST_DIR = "/run/user/0";
    private static final List<String> PROTECTED_PREFIXES = Collections.unmodifiableList(Arrays.asList(
        "/nix", "/dev", "/sys", "/proc", "/run", "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib64", "/root"));

    public final String rootfsPath;
    public final String shellPath;
    public final boolean fakeRoot;
    public final boolean usbSdlHid;
    final Endpoints endpoints;
    final boolean valid;
    final String effectiveUsername;
    final String homePath;
    final List<String> preparedBinds;
    final String runtimeHostDir;
    final boolean hasUsbTools;
    final boolean hasApiTools;
    final List<String> writablePaths;

    /** Addresses supplied by the session owner. A shell can have a session with no active endpoints. */
    static final class Endpoints {
        final String waylandDisplay;
        final String pulseServer;
        final Supplier<String> busSource;
        final Supplier<String> displaySource;

        Endpoints(String waylandDisplay, String pulseServer, Supplier<String> busSource, Supplier<String> displaySource) {
            this.waylandDisplay = "".equals(waylandDisplay) ? null : waylandDisplay;
            this.pulseServer = "".equals(pulseServer) ? null : pulseServer;
            this.busSource = busSource;
            this.displaySource = displaySource;
        }
    }

    static GuestLaunchSpec forSession(String rootfsPath, String shellPath, String[] binds,
                                      boolean fakeRoot, String username, boolean usbSdlHid, Endpoints endpoints) {
        return new GuestLaunchSpec(rootfsPath, shellPath, binds, fakeRoot, username, usbSdlHid,
            Objects.requireNonNull(endpoints), true);
    }

    static GuestLaunchSpec forStandalone(String rootfsPath, String shellPath, String[] binds) {
        return new GuestLaunchSpec(rootfsPath, shellPath, binds, true, null, false, null, true);
    }

    public static GuestLaunchSpec forDirect(String rootfsPath, String[] binds,
                                            boolean fakeRoot, String username) {
        return new GuestLaunchSpec(rootfsPath, null, binds, fakeRoot, username, false, null, false);
    }

    private GuestLaunchSpec(String rootfsPath, String shellPath, String[] binds,
                            boolean fakeRoot, String username, boolean usbSdlHid,
                            Endpoints endpoints, boolean requireShell) {
        this.rootfsPath = rootfsPath;
        this.shellPath = shellPath;
        this.fakeRoot = fakeRoot;

        String user = fakeRoot || username == null ? "" : username;
        effectiveUsername = user.isEmpty() ? "" : GuestConfigLogic.sanitizeUsername(user);
        homePath = effectiveUsername.isEmpty() ? "/root" : "/home/" + effectiveUsername;
        boolean inputsValid = validPath(rootfsPath) && (!requireShell || validPath(shellPath))
            && !hasNul(username) && user.equals(effectiveUsername)
            && (endpoints == null || (!hasNul(endpoints.waylandDisplay) && !hasNul(endpoints.pulseServer)));

        LinkedHashSet<String> writable = new LinkedHashSet<>();
        if (!fakeRoot) Collections.addAll(writable, "/tmp", "/var/tmp", RUNTIME_GUEST_DIR, homePath, "/mnt");
        Bind runtime = null;
        boolean usbTools = false, apiTools = false;
        // Empty slots count toward the limit. Keep only the first exact runtime bind so static and dynamic mounts agree.
        int limit = binds == null ? 0 : Math.min(binds.length, GuestConfigLogic.MAX_BINDS);
        List<String> snapshot = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            String raw = binds[i];
            if (raw == null || raw.isEmpty()) continue;
            Bind bind = Bind.parse(raw);
            if (bind == null) {
                // Leave syntax errors to Janux, but a NUL cannot be passed through execve.
                if (hasNul(raw)) inputsValid = false;
                snapshot.add(raw);
                continue;
            }
            String guest = bind.guest;
            if (guest.equals(RUNTIME_GUEST_DIR)) {
                if (runtime != null) continue;
                runtime = bind;
            }
            snapshot.add(raw);
            if (guest.equals(GuestConfigLogic.USB_TOOLS_GUEST_DIR)) usbTools = true;
            if (guest.equals(GuestConfigLogic.API_TOOLS_GUEST_DIR)) apiTools = true;
            if (!fakeRoot && !bind.readOnly && writable.size() < MAX_RO_WRITABLES
                    && shouldAutoWritableBind(guest, homePath)) writable.add(guest);
        }
        valid = inputsValid;
        preparedBinds = Collections.unmodifiableList(snapshot);
        runtimeHostDir = resolveRuntimeHostDir(runtime);
        this.endpoints = endpoints;
        this.usbSdlHid = runtimeHostDir != null && usbSdlHid;
        hasUsbTools = usbTools;
        hasApiTools = apiTools;
        writablePaths = Collections.unmodifiableList(new ArrayList<>(writable));
    }

    private static String resolveRuntimeHostDir(Bind runtime) {
        if (runtime == null || runtime.explicitHost == null || runtime.readOnly) return null;
        String host = runtime.explicitHost;
        if (!host.startsWith("/")) host = new File(host).getAbsolutePath();
        if (!host.startsWith("/")) return null;
        int end = host.length();
        while (end > 1 && host.charAt(end - 1) == '/') end--;
        if (end != host.length()) host = host.substring(0, end);
        return host.getBytes(StandardCharsets.UTF_8).length + 32 <= 4096 ? host : null;
    }

    /** Parse one Janux -b for launch decisions. A bare path has no explicit Android host. */
    private static final class Bind {
        final String explicitHost;
        final String guest;
        final boolean readOnly;

        private Bind(String explicitHost, String guest, boolean readOnly) {
            this.explicitHost = explicitHost;
            this.guest = guest;
            this.readOnly = readOnly;
        }

        static Bind parse(String raw) {
            if (raw == null || raw.isEmpty() || hasNul(raw)) return null;
            int colon = raw.indexOf(':');
            if (colon == 0) return null;
            int start = colon + 1;
            int option = colon < 0 ? -1 : raw.indexOf(':', start);
            int end = option < 0 ? raw.length() : option;
            if (start == end || raw.charAt(start) != '/') return null;
            while (end > start && raw.charAt(end - 1) == '/') end--;
            if (end == start) return null;
            boolean readOnly = false;
            if (option >= 0) {
                String mode = raw.substring(option + 1);
                readOnly = mode.equals("ro");
                if (!readOnly && !mode.equals("rw")) return null;
            }
            return new Bind(colon < 0 ? null : raw.substring(0, colon), raw.substring(start, end), readOnly);
        }
    }

    private static boolean validPath(String path) {
        return path != null && !path.isEmpty() && !hasNul(path);
    }

    private static boolean hasNul(String s) {
        return s != null && s.indexOf('\0') >= 0;
    }

    private static boolean shouldAutoWritableBind(String guest, String homePath) {
        if (guest.contains("/./") || guest.endsWith("/.") || guest.contains("/../") || guest.endsWith("/..")) {
            return false;
        }
        for (String prefix : PROTECTED_PREFIXES) {
            if (isPathPrefix(guest, prefix)) return false;
        }
        return !isPathPrefix(guest, "/tmp") && !isPathPrefix(guest, "/var/tmp")
            && !isPathPrefix(guest, "/mnt") && !isPathPrefix(guest, homePath);
    }

    private static boolean isPathPrefix(String path, String prefix) {
        return path.startsWith(prefix) && (path.length() == prefix.length() || path.charAt(prefix.length()) == '/');
    }
}
