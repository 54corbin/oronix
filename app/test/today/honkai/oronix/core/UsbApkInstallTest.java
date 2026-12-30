package today.honkai.oronix.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.ZipFile;
import today.honkai.oronix.core.ComponentHubLogic.ComponentStatus;
import today.honkai.oronix.core.ComponentHubLogic.LocalPackageStatus;
import today.honkai.oronix.core.UpdateManifestLogic.PackageRelease;
import today.honkai.oronix.usb.UsbBridgeLogic;
import today.honkai.oronix.usb.UsbToolsLogic;

/** Runs both in the ordinary JVM suite and against the compiled classes and APKs of a paired build. */
public final class UsbApkInstallTest {
    private static final String USB = UpdateManifestLogic.ID_USBBRIDGE;
    private static final int PROTOCOL = UsbBridgeLogic.PROTOCOL_VERSION;

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static ComponentStatus status(PackageRelease apk, LocalPackageStatus local, int code, int protocol) {
        return ComponentHubLogic.evaluateCompanionApk(USB, local, code, "", protocol, 43, PROTOCOL,
            apk, Map.of(), false);
    }

    private static PackageRelease remote(String url, int protocol) {
        return new PackageRelease(USB, UpdateManifestLogic.USBBRIDGE_PACKAGE, 2, "1.1.0", "a".repeat(64),
            123L, url, "", 0, protocol, "", "", "");
    }

    public static void main(String[] args) throws Exception {
        boolean paired = args.length != 0;
        String host = paired ? args[0] : "today.honkai.oronix";
        String peer = host + ".usbbridge";
        check(host.equals(UsbBridgeLogic.HOST_PACKAGE) && host.equals(UpdateManifestLogic.HOST_PACKAGE), "host ID");
        check(peer.equals(UpdateManifestLogic.expectedPackageNameForId(USB))
            && peer.equals(UsbBridgeLogic.COMPANION_PACKAGE)
            && peer.equals(UsbToolsLogic.EXTRACTOR_SPEC.companionPackage), "installer, Binder and CLI peer ID");
        check(UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION == PROTOCOL, "USB protocol");
        check(AppBuild.usesPublicManifest(UpdateManifestLogic.ID_ORONIX) == !host.endsWith(".local"), "host feed");
        check(AppBuild.hasBundledUsb(USB) == paired && AppBuild.usesPublicManifest(USB) != paired, "USB feed");

        String url = "https://github.com/Era-Nova/oronix-usbbridge/releases/download/v1.1.0/oronix-usbbridge.apk";
        LocalPackageStatus missing = LocalPackageStatus.NOT_INSTALLED;
        PackageRelease online = remote(url, PROTOCOL);
        check(status(online, missing, 0, 0).canInstallApk() != paired, "public release cannot replace bundled APK");
        check(!status(remote(url, PROTOCOL + 1), missing, 0, 0).canInstallApk(), "wrong remote protocol");
        check(!status(remote("file:///" + AppBuild.USB_ASSET, PROTOCOL), missing, 0, 0).canInstallApk(), "file URL");

        PackageRelease apk = paired ? AppBuild.BUNDLED_USB : online;
        if (paired) {
            byte[] bytes = Files.readAllBytes(Path.of(args[2]));
            try (ZipFile zip = new ZipFile(args[1])) {
                check(Arrays.equals(bytes, zip.getInputStream(zip.getEntry("assets/" + AppBuild.USB_ASSET))
                    .readAllBytes()), "embedded APK differs from signed companion");
            }
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(bytes);
            check(peer.equals(apk.packageName) && apk.sizeBytes == bytes.length
                && apk.sha256.equals(String.format("%064x", new BigInteger(1, sha))), "build-pinned metadata");
        }
        ComponentStatus first = status(apk, missing, 0, 0);
        check(first.canInstallApk() && !first.actionableUpdate && first.hasDirectDownload() != paired, "first install");
        int code = apk.versionCode;
        LocalPackageStatus ok = LocalPackageStatus.OK;
        check(status(apk, ok, code - 1, PROTOCOL).canInstallApk(), "upgrade");
        check(!status(apk, ok, code, PROTOCOL).canInstallApk(), "already installed");
        check(status(apk, ok, code, PROTOCOL + 1).canInstallApk(), "repair incompatible protocol");
        check(!status(apk, ok, code + 1, PROTOCOL + 1).canInstallApk(), "no downgrade during repair");
        for (LocalPackageStatus blocked : new LocalPackageStatus[] { LocalPackageStatus.SIGNATURE_MISMATCH,
                LocalPackageStatus.UID_INVALID, LocalPackageStatus.DISABLED }) {
            check(!status(apk, blocked, code - 1, PROTOCOL).canInstallApk(), "blocked: " + blocked);
        }
        System.out.println("UsbApkInstallTest: passed for " + peer + " (bundled=" + paired + ")");
    }
}
