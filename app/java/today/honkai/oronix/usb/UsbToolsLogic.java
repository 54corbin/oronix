package today.honkai.oronix.usb;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.core.CompanionToolsLogic;

/** USB tools configuration, per-instance enablement and virtual serial launch policy. */
public final class UsbToolsLogic {
    public static final String ASSET_REL_PATH = "assets/bin/arm64-v8a/oronix-usb-tools";
    public static final String GUEST_TOOLS_DIR = "/run/oronix/usb-tools";
    public static final String GUEST_VTTY_DIR = "/run/oronix/vtty";
    public static final String TOOL_BIN_NAME = "oronix-usb-tools";
    private static final String[] APPLET_LINKS = {
        "oronix-usb",
        "oronix-usb-serial",
        "oronix-usb-flash"
    };
    public static final List<String> APPLET_LINK_LIST = Collections.unmodifiableList(Arrays.asList(APPLET_LINKS));
    public static final String VTTY_DAEMON_GUEST_BIN = GUEST_TOOLS_DIR + "/oronix-usb-serial";
    public static final CompanionToolsLogic.Spec EXTRACTOR_SPEC = new CompanionToolsLogic.Spec(
        UsbBridgeLogic.COMPANION_PACKAGE, "usb-tools", ASSET_REL_PATH, TOOL_BIN_NAME,
        CompanionToolsLogic.MAX_ASSET_BYTES, "UsbTools");

    private UsbToolsLogic() {}

    public static String cacheDirName(long versionCode, long lastUpdateTime) {
        return CompanionToolsLogic.cacheDirName(versionCode, lastUpdateTime, "");
    }

    /** Returns {@code true} iff both the global USB Bridge master switch and the instance switch are ON. */
    public static boolean isUsbEffectivelyEnabled(boolean globalEnabled, boolean instanceEnabled) {
        return globalEnabled && instanceEnabled;
    }

    /** Returns {@code true} iff {@code vtty-daemon} and {@code /run/oronix/vtty} should activate for an instance. */
    public static boolean shouldStartVtty(boolean effectiveUsb, boolean hasUsbTools, boolean hasRuntimeDir) {
        return effectiveUsb && hasUsbTools && hasRuntimeDir;
    }

    public static boolean shouldEnableSdlHidLibusb(boolean endpointActive, boolean globalUsbEnabled,
                                                   boolean sdlHidPrefEnabled) {
        return endpointActive && globalUsbEnabled && sdlHidPrefEnabled;
    }

    /**
     * Returns {@code true} iff toggling per-instance USB passthrough requires restarting the
     * instance for bind-mount changes to take effect (the instance is running and its current
     * USB mount state differs from {@code wantEnabled}).
     */
    public static boolean needsRestartAfterToggle(boolean running, boolean usbActiveNow, boolean wantEnabled) {
        return running && (usbActiveNow != wantEnabled);
    }

    /** Formats the read-only bind spec {@code <hostDir>:/run/oronix/usb-tools:ro}, or {@code null} if invalid. */
    public static String buildUsbToolsBindSpec(String hostDir) {
        return CompanionToolsLogic.buildBindSpec(hostDir, GUEST_TOOLS_DIR, true);
    }

    /** Formats the bind spec {@code <hostDir>:/run/oronix/vtty}, or {@code null} if invalid. */
    public static String buildVttyBindSpec(String hostDir) {
        return CompanionToolsLogic.buildBindSpec(hostDir, GUEST_VTTY_DIR, false);
    }

    /** Builds the POSIX shell command used by {@code VttySupervisor} to launch {@code vtty-daemon}. */
    public static String buildVttyDaemonCommand() {
        return "unset LD_PRELOAD; export ORONIX_DISABLE_ZINK_SHIM=1; exec '"
            + VTTY_DAEMON_GUEST_BIN + "' --vtty-daemon '" + GUEST_VTTY_DIR + "'";
    }
}
