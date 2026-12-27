package today.honkai.oronix.api;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM enablement helpers, cache directory naming, applet symlink planner,
 * stale cache pruning planner, and read-only bind spec formatter for companion-embedded
 * {@code oronix-api-tools}.
 *
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class ApiToolsLogic {
    private static final List<String> CORE_LINKS = ApiBridgeLogic.CORE_APPLET_LINKS;
    private static final List<String> ALL_LINKS;
    static {
        List<String> combined = new ArrayList<>(
            ApiBridgeLogic.CORE_APPLET_LINKS.size() + ApiBridgeLogic.TERMUX_COMPAT_APPLETS.size());
        combined.addAll(ApiBridgeLogic.CORE_APPLET_LINKS);
        combined.addAll(ApiBridgeLogic.TERMUX_COMPAT_APPLETS);
        ALL_LINKS = Collections.unmodifiableList(combined);
    }

    private ApiToolsLogic() {}

    /** Returns {@code true} iff both the global API Bridge master switch and the instance switch are ON. */
    public static boolean isApiEffectivelyEnabled(boolean globalEnabled, boolean instanceEnabled) {
        return globalEnabled && instanceEnabled;
    }

    /**
     * Returns {@code true} iff toggling per-instance API Bridge requires restarting the instance
     * for socket/tools bind-mount changes to take effect.
     */
    public static boolean needsRestartAfterToggle(
            boolean instanceRunning, boolean apiActiveInSession, boolean wantEnabled) {
        return instanceRunning && (wantEnabled != apiActiveInSession);
    }

    /**
     * Formats the deterministic per-version cache directory name
     * {@code <versionCode>-<lastUpdateTime>-t1} (when {@code termuxCompat} is true) or
     * {@code <versionCode>-<lastUpdateTime>-t0} (when false).
     */
    public static String cacheDirName(long versionCode, long lastUpdateTime, boolean termuxCompat) {
        if (versionCode < 0L || lastUpdateTime < 0L) {
            throw new IllegalArgumentException(
                "versionCode and lastUpdateTime must be non-negative: "
                    + versionCode + ", " + lastUpdateTime);
        }
        return versionCode + "-" + lastUpdateTime + (termuxCompat ? "-t1" : "-t0");
    }

    /**
     * Returns the immutable list of applet symlink names to stage alongside
     * {@link ApiBridgeLogic#TOOL_BIN_NAME}: {@code ["oronix-api"]} when {@code termuxCompat} is
     * {@code false}, or {@code CORE_APPLET_LINKS + TERMUX_COMPAT_APPLETS} (25 links) when {@code true}.
     */
    public static List<String> plannedSymlinks(boolean termuxCompat) {
        return termuxCompat ? ALL_LINKS : CORE_LINKS;
    }

    /** Formats the read-only bind spec {@code <hostDir>:/run/oronix/api-tools:ro}, or {@code null} if invalid. */
    public static String buildApiToolsBindSpec(String hostDir) {
        String norm = normalizeSafeHostDir(hostDir);
        return norm != null ? (norm + ":" + ApiBridgeLogic.GUEST_TOOLS_DIR + ":ro") : null;
    }

    /** Returns {@code true} if {@code name} is a safe single-segment cache child name. */
    public static boolean isSafeCacheEntryName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) return false;
        if (".".equals(name) || "..".equals(name)) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0') return false;
        }
        return true;
    }

    /**
     * Plans stale cache child names to delete, keeping {@code keepName} and any directory name
     * still actively bind-mounted by running instances ({@code activeDirNames}).
     */
    public static List<String> planStaleCacheRemovals(
            Collection<String> existingNames,
            String keepName,
            Set<String> activeDirNames) {
        if (existingNames == null || existingNames.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> keepSet = new HashSet<>();
        if (keepName != null && !keepName.isEmpty()) {
            keepSet.add(keepName);
        }
        if (activeDirNames != null) {
            for (String active : activeDirNames) {
                if (active != null && !active.isEmpty()) {
                    keepSet.add(active);
                }
            }
        }
        Set<String> seen = new HashSet<>();
        List<String> removals = new ArrayList<>();
        for (String name : existingNames) {
            if (!isSafeCacheEntryName(name)) continue;
            if (keepSet.contains(name)) continue;
            if (seen.add(name)) {
                removals.add(name);
            }
        }
        if (removals.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.sort(removals);
        return Collections.unmodifiableList(removals);
    }

    private static String normalizeSafeHostDir(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() < 2 || !s.startsWith("/")) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':' || c == '\n' || c == '\r' || c == '\0') return null;
        }
        int end = s.length();
        while (end > 1 && s.charAt(end - 1) == '/') end--;
        if (end <= 1) return null;
        return s.substring(0, end);
    }
}
