package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Collections;

final class JanuxArgvBuilder {
    private static final String[] BOX64_CANDIDATES = {
        "box64", "/usr/local/bin/box64", "/usr/bin/box64",
        "/root/.nix-profile/bin/box64", "/run/current-system/sw/bin/box64"
    };

    private JanuxArgvBuilder() {}

    static String[] build(String januxPath, GuestLaunchSpec spec, String cmd) {
        if (spec == null || !spec.valid || januxPath == null || januxPath.isEmpty()
                || januxPath.indexOf('\0') >= 0 || (cmd != null && cmd.indexOf('\0') >= 0)) return null;

        ArrayList<String> argv = new ArrayList<>();
        argv.add(januxPath);
        if (spec.fakeRoot) argv.add("--fake-root");
        Collections.addAll(argv, "--try-cwd", spec.effectiveUsername.isEmpty() ? "/" : spec.homePath);
        if (spec.runtimeHostDir != null) {
            String stateDir = "/".equals(spec.runtimeHostDir) ? "/.sysv" : spec.runtimeHostDir + "/.sysv";
            Collections.addAll(argv, "--state-dir", stateDir);
        }
        if (!spec.fakeRoot) {
            argv.add("--ro-root");
            for (String path : spec.writablePaths) {
                argv.add("-w");
                argv.add(path);
            }
        }
        for (String bind : spec.preparedBinds) {
            argv.add("-b");
            argv.add(bind);
        }
        for (String arch : new String[] {"x86_64", "i386"}) {
            for (String interp : BOX64_CANDIDATES) {
                argv.add("--binfmt");
                argv.add(arch + "=" + interp);
            }
        }
        Collections.addAll(argv, "--", spec.rootfsPath, spec.shellPath);
        if (cmd != null && !cmd.isEmpty()) {
            Collections.addAll(argv, "-lc", cmd);
        } else {
            argv.add("-l");
        }
        return argv.toArray(new String[0]);
    }
}
