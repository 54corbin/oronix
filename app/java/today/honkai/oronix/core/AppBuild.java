package today.honkai.oronix.core;

/** Build-time application identity, independent of the Java/JNI namespace. */
public final class AppBuild {
    private AppBuild() {}

    // The paired APK builder sets these values in its private staging tree only.
    public static final boolean LOCAL = false;
    public static final String PACKAGE_NAME = LOCAL ? "today.honkai.oronix.local" : "today.honkai.oronix";
    public static final String LABEL = LOCAL ? "Oronix Local" : "Oronix";
    public static final String SHORTCUT_SCHEME = LOCAL ? "oronix-local" : "oronix";

    public static final String USB_ASSET = "companions/usbbridge.apk";
    public static final UpdateManifestLogic.PackageRelease BUNDLED_USB = usbRelease(0, "", "", 0L);

    private static UpdateManifestLogic.PackageRelease usbRelease(int code, String version, String sha, long size) {
        if (code == 0) return null;
        return new UpdateManifestLogic.PackageRelease(UpdateManifestLogic.ID_USBBRIDGE,
            UpdateManifestLogic.USBBRIDGE_PACKAGE, code, version, sha, size,
            "", "", 0, UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION, "", "", "");
    }

    public static boolean hasBundledUsb(String id) {
        return BUNDLED_USB != null && UpdateManifestLogic.ID_USBBRIDGE.equals(id);
    }

    /** Neither a cached release nor a refresh can replace a paired APK. */
    public static boolean usesPublicManifest(String id) {
        return !hasBundledUsb(id) && !(LOCAL && UpdateManifestLogic.ID_ORONIX.equals(id));
    }
}
