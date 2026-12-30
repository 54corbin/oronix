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
    public static final UpdateManifestLogic.PackageRelease BUNDLED_USB = null;

    public static boolean hasBundledUsb(String id) {
        return BUNDLED_USB != null && UpdateManifestLogic.ID_USBBRIDGE.equals(id);
    }
}
