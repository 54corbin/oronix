package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.regex.Pattern;

final class JanuxArgvBuilder {
    static final int MAX_BINDS = 128;
    static final int MAX_RO_WRITABLES = 128;

    private static final Pattern HOME_USER = Pattern.compile("[a-z_][a-z0-9_-]{0,31}");
    private static final String[] PROTECTED_PREFIXES = {
        "/nix", "/dev", "/sys", "/proc", "/run", "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib64", "/root"
    };

    private JanuxArgvBuilder() {}

    /** Take one snapshot for both argv and native envp, counting empty slots against the raw limit. */
    static String[] prepareBinds(String[] binds) {
        if (binds == null || binds.length == 0) return new String[0];
        int limit = Math.min(binds.length, MAX_BINDS);
        String[] snapshot = new String[limit];
        int count = 0;
        for (int i = 0; i < limit; i++) {
            String bind = binds[i];
            if (bind == null || bind.isEmpty()) continue;
            if (hasNul(bind)) return null;
            snapshot[count++] = bind;
        }
        return count == limit ? snapshot : Arrays.copyOf(snapshot, count);
    }

    static String[] build(String januxPath, String rootfsPath, String shellPath, String cmd,
                          String[] preparedBinds, boolean fakeRoot, String username) {
        if (januxPath == null || januxPath.isEmpty() || hasNul(januxPath)
                || rootfsPath == null || rootfsPath.isEmpty() || hasNul(rootfsPath)
                || shellPath == null || shellPath.isEmpty() || hasNul(shellPath)
                || hasNul(cmd) || hasNul(username)) return null;

        int nbinds = preparedBinds == null ? 0 : Math.min(preparedBinds.length, MAX_BINDS);
        ArrayList<String> argv = new ArrayList<>();
        argv.add(januxPath);
        if (!fakeRoot) {
            argv.add("--no-fake-root");
            if (username != null && !username.isEmpty()) {
                argv.add("--user");
                argv.add(username);
            }
            String homePath = isValidHomeUserForW(username) ? "/home/" + username : "/root";
            argv.add("--ro-root");
            LinkedHashSet<String> wSeen = new LinkedHashSet<>();
            Collections.addAll(wSeen, "/tmp", "/var/tmp", "/run/user/0", homePath, "/mnt");
            for (int i = 0; i < nbinds && wSeen.size() < MAX_RO_WRITABLES; i++) {
                String bind = preparedBinds[i];
                if (bind == null || bind.isEmpty()) continue;
                int start = bind.indexOf(':') + 1;
                int option = bind.indexOf(':', start);
                if (option >= 0 && !bind.substring(option + 1).equals("rw")) continue;
                int end = option < 0 ? bind.length() : option;
                while (end - start > 1 && bind.charAt(end - 1) == '/') end--;
                String guest = bind.substring(start, end);
                if (shouldAutoWritableBind(guest, homePath)) wSeen.add(guest);
            }
            for (String path : wSeen) {
                argv.add("-w");
                argv.add(path);
            }
        }

        for (int i = 0; i < nbinds; i++) {
            String bind = preparedBinds[i];
            if (bind == null || bind.isEmpty()) continue;
            if (hasNul(bind)) return null;
            argv.add("-b");
            argv.add(bind);
        }
        argv.add("--");
        argv.add(rootfsPath);
        argv.add(shellPath);
        if (cmd != null && !cmd.isEmpty()) {
            argv.add("-lc");
            argv.add(cmd);
        } else {
            argv.add("-l");
        }
        return argv.toArray(new String[0]);
    }

    private static boolean hasNul(String s) {
        return s != null && s.indexOf('\0') >= 0;
    }

    private static boolean isValidHomeUserForW(String username) {
        return username != null && !username.equals("root") && HOME_USER.matcher(username).matches();
    }

    private static boolean shouldAutoWritableBind(String guest, String homePath) {
        if (guest.length() < 2 || guest.charAt(0) != '/') return false;
        if (guest.contains("/./") || guest.endsWith("/.") || guest.contains("/../") || guest.endsWith("/..")) {
            return false;
        }
        for (String prefix : PROTECTED_PREFIXES) {
            if (isPathPrefix(guest, prefix)) return false;
        }
        return !isPathPrefix(guest, "/tmp") && !isPathPrefix(guest, "/var/tmp")
            && !isPathPrefix(guest, "/mnt") && !isPathPrefix(guest, homePath);
    }

    private static boolean isPathPrefix(String path, String prefix) {
        return path.startsWith(prefix) && (path.length() == prefix.length() || path.charAt(prefix.length()) == '/');
    }
}
