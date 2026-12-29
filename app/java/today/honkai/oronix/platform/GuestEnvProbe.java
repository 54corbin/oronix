package today.honkai.oronix.platform;

import java.io.File;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;

/** Read live runtime markers and the current PulseAudio port for each launch. */
final class GuestEnvProbe {
    private GuestEnvProbe() {}

    static String[] buildLaunchEnv(String rootfsPath, String[] preparedBinds) {
        String rtDir = GuestEnvBuilder.findRuntimeDir(preparedBinds);
        boolean hasRt = rtDir != null;
        String pulseServer = GuestEnvBuilder.formatPulseServer(PulseServer.port(), hasRt);
        boolean hasBus = false;
        boolean hasWlDmabuf = false;
        boolean hasUsbSdlHid = false;
        String xdisplay = "";
        if (hasRt) {
            hasBus = PosixFs.isSocketNoFollow(new File(rtDir, "bus"));
            hasWlDmabuf = PosixFs.isRegularFileNoFollow(new File(rtDir, GuestConfigLogic.WL_DMABUF_MARKER));
            hasUsbSdlHid = PosixFs.isRegularFileNoFollow(new File(rtDir, GuestConfigLogic.USB_SDL_HID_MARKER));
            xdisplay = GuestEnvBuilder.parseXwaylandDisplay(
                PosixFs.readPrivateTextNoFollow(new File(rtDir, GuestConfigLogic.XWL_DISPLAY_MARKER), 15));
        }

        String vkIcd = "";
        if (rootfsPath != null && rootfsPath.startsWith("/")) {
            String rawIcd = PosixFs.readPrivateTextNoFollow(new File(rootfsPath, "etc/oronix/vk-icd"), 1024);
            if (rawIcd != null && !rawIcd.isEmpty()) {
                boolean hasCustom = PosixFs.isRegularFileNoFollow(new File(rootfsPath, "etc/oronix/vk-icd-custom"));
                vkIcd = GuestEnvBuilder.resolveSpawnVkIcd(rawIcd, hasCustom, hasWlDmabuf);
            }
        }
        return GuestEnvBuilder.build(System.getenv(), pulseServer, hasBus, xdisplay, vkIcd, hasUsbSdlHid);
    }
}
