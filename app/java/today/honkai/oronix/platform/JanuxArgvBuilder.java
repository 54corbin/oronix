package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Collections;
import today.honkai.oronix.core.GuestConfigLogic;

final class JanuxArgvBuilder {
    private JanuxArgvBuilder() {}

    static String[] build(String januxPath, GuestLaunchSpec spec, String cmd) {
        if (spec == null || !spec.valid || januxPath == null || januxPath.isEmpty()
                || januxPath.indexOf('\0') >= 0 || (cmd != null && cmd.indexOf('\0') >= 0)) return null;

        ArrayList<String> argv = new ArrayList<>();
        argv.add(januxPath);
        if (!spec.fakeRoot) {
            argv.add("--no-fake-root");
            if (!spec.effectiveUsername.isEmpty()) Collections.addAll(argv, "--user", spec.effectiveUsername);
            argv.add("--ro-root");
            for (String path : spec.writablePaths) {
                argv.add("-w");
                argv.add(path);
            }
        }
        if (spec.hasUsbTools) Collections.addAll(argv, "--append-path", GuestConfigLogic.USB_TOOLS_GUEST_DIR);
        if (spec.hasApiTools) Collections.addAll(argv, "--append-path", GuestConfigLogic.API_TOOLS_GUEST_DIR);
        for (String bind : spec.preparedBinds) {
            argv.add("-b");
            argv.add(bind);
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
