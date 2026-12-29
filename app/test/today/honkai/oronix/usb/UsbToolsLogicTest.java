package today.honkai.oronix.usb;

import java.util.List;
import today.honkai.oronix.core.CompanionToolsLogic;

public final class UsbToolsLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        /* 1. Frozen contract constants */
        check("assets/bin/arm64-v8a/oronix-usb-tools".equals(UsbToolsLogic.ASSET_REL_PATH),
            "ASSET_REL_PATH matches contract");
        check("/run/oronix/usb-tools".equals(UsbToolsLogic.GUEST_TOOLS_DIR),
            "GUEST_TOOLS_DIR matches contract");
        check("/run/oronix/vtty".equals(UsbToolsLogic.GUEST_VTTY_DIR),
            "GUEST_VTTY_DIR matches contract");
        check("oronix-usb-tools".equals(UsbToolsLogic.TOOL_BIN_NAME),
            "TOOL_BIN_NAME matches contract");
        CompanionToolsLogic.Spec spec = UsbToolsLogic.EXTRACTOR_SPEC;
        check(UsbBridgeLogic.COMPANION_PACKAGE.equals(spec.companionPackage), "USB package");
        check("usb-tools".equals(spec.cacheSubdir), "USB cache");
        check(UsbToolsLogic.ASSET_REL_PATH.equals(spec.assetRelPath), "USB asset");
        check(UsbToolsLogic.TOOL_BIN_NAME.equals(spec.toolBinName), "USB binary");
        check(spec.maxAssetBytes == 4 * 1024 * 1024, "USB 4 MiB limit");
        check("UsbTools".equals(spec.logSource), "USB log source");
        check(List.of("oronix-usb", "oronix-usb-serial", "oronix-usb-flash")
            .equals(UsbToolsLogic.APPLET_LINK_LIST), "USB applet links");
        try {
            UsbToolsLogic.APPLET_LINK_LIST.set(0, "changed");
            throw new AssertionError("mutable USB applet list");
        } catch (UnsupportedOperationException expected) {
            passed++;
        }

        /* 2. USB cache names have no suffix */
        check("10002-1712345678901".equals(UsbToolsLogic.cacheDirName(10002L, 1712345678901L)),
            "cacheDirName formats <verCode>-<lastUpdateTime>");
        check("0-0".equals(UsbToolsLogic.cacheDirName(0L, 0L)), "cacheDirName allows 0-0");

        /* 3. Effective USB & vtty enablement helpers */
        check(!UsbToolsLogic.isUsbEffectivelyEnabled(false, false), "effectiveUsb(false, false) == false");
        check(!UsbToolsLogic.isUsbEffectivelyEnabled(false, true), "effectiveUsb(false, true) == false");
        check(!UsbToolsLogic.isUsbEffectivelyEnabled(true, false), "effectiveUsb(true, false) == false");
        check(UsbToolsLogic.isUsbEffectivelyEnabled(true, true), "effectiveUsb(true, true) == true");

        check(UsbToolsLogic.shouldStartVtty(true, true, true), "shouldStartVtty all true");
        check(!UsbToolsLogic.shouldStartVtty(false, true, true), "shouldStartVtty false when usb off");
        check(!UsbToolsLogic.shouldStartVtty(true, false, true), "shouldStartVtty false when tools missing");
        check(!UsbToolsLogic.shouldStartVtty(true, true, false), "shouldStartVtty false when rt missing");

        check(UsbToolsLogic.shouldEnableSdlHidLibusb(true, true, true), "SDL HID enabled");
        check(!UsbToolsLogic.shouldEnableSdlHidLibusb(false, true, true), "inactive endpoint");
        check(!UsbToolsLogic.shouldEnableSdlHidLibusb(true, false, true), "global USB off");
        check(!UsbToolsLogic.shouldEnableSdlHidLibusb(true, true, false), "SDL HID preference off");

        /* 4. Per-instance USB toggle restart-needed truth table */
        check(!UsbToolsLogic.needsRestartAfterToggle(false, false, false), "stopped -> no restart (F,F,F)");
        check(!UsbToolsLogic.needsRestartAfterToggle(false, false, true), "stopped -> no restart (F,F,T)");
        check(!UsbToolsLogic.needsRestartAfterToggle(false, true, false), "stopped -> no restart (F,T,F)");
        check(!UsbToolsLogic.needsRestartAfterToggle(false, true, true), "stopped -> no restart (F,T,T)");
        check(!UsbToolsLogic.needsRestartAfterToggle(true, false, false), "running without USB, want OFF -> no restart");
        check(UsbToolsLogic.needsRestartAfterToggle(true, false, true), "running without USB, want ON -> restart");
        check(UsbToolsLogic.needsRestartAfterToggle(true, true, false), "running with USB, want OFF -> restart");
        check(!UsbToolsLogic.needsRestartAfterToggle(true, true, true), "running with USB, want ON -> no restart");

        /* 5. Bind specs & daemon command */
        check("/data/nb/usb-tools/1-2:/run/oronix/usb-tools:ro".equals(
                UsbToolsLogic.buildUsbToolsBindSpec("/data/nb/usb-tools/1-2/")),
            "buildUsbToolsBindSpec trims trailing slash and appends :ro");
        check("/data/nb/vtty/nix:/run/oronix/vtty".equals(
                UsbToolsLogic.buildVttyBindSpec("/data/nb/vtty/nix")),
            "buildVttyBindSpec builds guest /run/oronix/vtty bind");
        check(UsbToolsLogic.buildUsbToolsBindSpec("relative") == null, "rejects relative host dir");
        check(UsbToolsLogic.buildUsbToolsBindSpec("/") == null, "rejects root host dir");
        check(UsbToolsLogic.buildUsbToolsBindSpec("/bad:dir") == null, "rejects colon in host dir");
        check(UsbToolsLogic.buildVttyBindSpec(null) == null, "rejects null host dir");

        String cmd = UsbToolsLogic.buildVttyDaemonCommand();
        check(cmd.contains("'/run/oronix/usb-tools/oronix-usb-serial'")
                && cmd.contains("--vtty-daemon")
                && cmd.contains("'/run/oronix/vtty'"),
            "vtty daemon command targets frozen guest paths: " + cmd);

        System.out.println("UsbToolsLogicTest: " + passed + " checks passed");
    }
}
