package today.honkai.oronix.platform;

import java.io.File;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;

/** Read the current display, PulseAudio port and runtime markers for each launch. */
final class GuestEnvProbe {
    private GuestEnvProbe() {}

    static String[] buildLaunchEnv(GuestLaunchSpec spec) {
        if (spec == null || !spec.valid) return null;
        String rtDir = spec.runtimeHostDir;
        boolean hasRt = rtDir != null;
        String pulseServer = GuestEnvBuilder.formatPulseServer(PulseServer.port(), hasRt);
        boolean hasBus = false;
        boolean hasWlDmabuf = false;
        boolean hasUsbSdlHid = hasRt && spec.usbSdlHid;
        String xdisplay = "";
        if (hasRt) {
            hasBus = PosixFs.isSocketNoFollow(new File(rtDir, "bus"));
            hasWlDmabuf = PosixFs.isRegularFileNoFollow(new File(rtDir, GuestConfigLogic.WL_DMABUF_MARKER));
            if (spec.displaySource != null) {
                xdisplay = GuestEnvBuilder.parseXwaylandDisplay(spec.displaySource.get());
            }
        }

        String rootfsPath = spec.rootfsPath;
        String vkIcd = "";
        if (rootfsPath.startsWith("/")) {
            String rawIcd = PosixFs.readPrivateTextNoFollow(new File(rootfsPath, "etc/oronix/vk-icd"), 1024);
            if (rawIcd != null && !rawIcd.isEmpty()) {
                boolean hasCustom = PosixFs.isRegularFileNoFollow(new File(rootfsPath, "etc/oronix/vk-icd-custom"));
                vkIcd = GuestEnvBuilder.resolveSpawnVkIcd(rawIcd, hasCustom, hasWlDmabuf);
            }
        }
        return GuestEnvBuilder.build(System.getenv(), pulseServer, hasBus, xdisplay, vkIcd, hasUsbSdlHid);
    }
}
