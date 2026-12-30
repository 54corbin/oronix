package today.honkai.oronix.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.core.CompanionToolsLogic;

/** API tools configuration, per-instance enablement and optional Termux applets. */
public final class ApiToolsLogic {
    public static final CompanionToolsLogic.Spec EXTRACTOR_SPEC = new CompanionToolsLogic.Spec(
        ApiBridgeLogic.COMPANION_PACKAGE, "api-tools", ApiBridgeLogic.ASSET_REL_PATH,
        ApiBridgeLogic.TOOL_BIN_NAME, ApiBridgeLogic.MAX_ASSET_BYTES, "ApiTools");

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

    public static String cacheSuffix(boolean termuxCompat) {
        return termuxCompat ? "-t1" : "-t0";
    }

    public static String cacheDirName(long versionCode, long lastUpdateTime, boolean termuxCompat) {
        return CompanionToolsLogic.cacheDirName(versionCode, lastUpdateTime, cacheSuffix(termuxCompat));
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
        return CompanionToolsLogic.buildBindSpec(hostDir, ApiBridgeLogic.GUEST_TOOLS_DIR, true);
    }
}
