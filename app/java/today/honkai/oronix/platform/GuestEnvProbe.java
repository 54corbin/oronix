package today.honkai.oronix.platform;

import java.io.File;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;

/** Resolve the live X11 display and GPU files for a session shell. */
final class GuestEnvProbe {
    private GuestEnvProbe() {}

    static String[] buildLaunchEnv(GuestLaunchSpec spec) {
        if (spec == null || !spec.valid || spec.endpoints == null) return null;
        String rtDir = spec.runtimeHostDir;
        boolean hasWlDmabuf = false;
        String xdisplay = "";
        if (rtDir != null) {
            hasWlDmabuf = PosixFs.isRegularFileNoFollow(new File(rtDir, GuestConfigLogic.WL_DMABUF_MARKER));
            if (spec.endpoints.displaySource != null) {
                xdisplay = GuestEnvBuilder.parseXwaylandDisplay(spec.endpoints.displaySource.get());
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
        return GuestEnvBuilder.build(spec, System.getenv(), xdisplay, vkIcd);
    }
}
