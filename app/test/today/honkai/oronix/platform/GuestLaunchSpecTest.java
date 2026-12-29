package today.honkai.oronix.platform;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

public final class GuestLaunchSpecTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GuestLaunchSpec spec(String... binds) {
        return new GuestLaunchSpec("/rootfs", "/bin/sh", binds, false, "alice", true, null);
    }

    private static void testSnapshot() {
        String[] binds = { "/a:/run/user/0:rw", "/tools:/run/oronix/usb-tools/:ro", "/work///" };
        Supplier<String> source = () -> { throw new AssertionError("display read during construction"); };
        GuestLaunchSpec launch = new GuestLaunchSpec("/rootfs", "/bin/sh", binds, false, "alice", true, source);
        Arrays.fill(binds, "/b:/other");
        check(launch.valid && "/a:/run/user/0:rw".equals(launch.preparedBinds.get(0)), "caller changed the snapshot");
        check("/a".equals(launch.runtimeHostDir) && launch.hasUsbTools && !launch.hasApiTools, "derived binds");
        check(launch.writablePaths.equals(List.of("/tmp", "/var/tmp", "/run/user/0", "/home/alice", "/mnt", "/work")),
            "normalized writable paths");

        String[] slots = new String[131];
        slots[0] = "";
        slots[127] = "/last";
        slots[128] = "/late:/run/user/0";
        slots[129] = "/run/oronix/api-tools";
        slots[130] = "/ignored\0";
        GuestLaunchSpec limited = spec(slots);
        check(limited.valid && limited.preparedBinds.equals(List.of("/last")), "128 raw slots");
        check(limited.runtimeHostDir == null && !limited.hasApiTools, "late binds affected launch");
        slots[127] = "/bad\0bind";
        GuestLaunchSpec invalid = spec(slots);
        check(!invalid.valid && invalid.preparedBinds == null, "embedded NUL in last retained slot");
        check(spec((String[]) null).preparedBinds.isEmpty() && spec().preparedBinds.isEmpty(), "no binds");
    }

    private static void testRuntimeDir() {
        for (String suffix : new String[] { "", ":rw", "///", "/:rw" }) {
            GuestLaunchSpec launch = spec("/first:/run/user/0" + suffix, "/second:/run/user/0");
            check("/first".equals(launch.runtimeHostDir), "first writable runtime " + suffix);
        }
        check(spec("/first:/run/user/0:ro", "/second:/run/user/0:rw").runtimeHostDir == null,
            "read-only runtime takes precedence");
        check(spec("/run/user/0", "/second:/run/user/0:rw").runtimeHostDir == null,
            "bare runtime takes precedence");
        check(spec("/a:/run/user/00", "/b:/run/user/0/bus").runtimeHostDir == null,
            "runtime requires an exact guest");
        String[] malformed = { ":/run/user/0", "relative:host:/run/user/0", "/a:/run/user/0:",
            "/b:/run/user/0:RO", "/c:/run/user/0:bad", "/d:/run/user/0:rw:ro" };
        check(spec(malformed).runtimeHostDir == null, "invalid runtime bind");
        check("relative".equals(spec("relative:host:/run/user/0", "relative:/run/user/0").runtimeHostDir),
            "skip malformed bind before a valid relative host");
        for (String host : new String[] { "a".repeat(4064), "文本".repeat(676) + "🍉🍉" }) {
            check(host.equals(spec(host + ":/run/user/0:rw").runtimeHostDir), "4064 UTF-8 bytes");
            check(spec(host + "a:/run/user/0", "/next:/run/user/0").runtimeHostDir == null,
                "oversized first host takes precedence");
        }
    }

    private static void testUser() {
        GuestLaunchSpec alice = spec();
        check(alice.valid && "alice".equals(alice.effectiveUsername) && "/home/alice".equals(alice.homePath),
            "non-root home");
        for (String user : new String[] { null, "" }) {
            GuestLaunchSpec empty = new GuestLaunchSpec("/rootfs", "/bin/sh", null, false, user, false, null);
            check(empty.valid && empty.effectiveUsername.isEmpty() && "/root".equals(empty.homePath),
                "no non-root username");
        }
        for (String user : new String[] { "root", "guest", "nobody", " alice", "alice ", " ", "Bad/user",
                "1name", "a".repeat(33) }) {
            check(!new GuestLaunchSpec("/rootfs", "/bin/sh", null, false, user, false, null).valid,
                "accepted invalid username " + user);
            GuestLaunchSpec root = new GuestLaunchSpec("/rootfs", "/bin/sh", null, true, user, false, null);
            check(root.valid && root.effectiveUsername.isEmpty() && "/root".equals(root.homePath)
                && root.writablePaths.isEmpty(), "fake root ignores username " + user);
        }
        for (boolean fakeRoot : new boolean[] { true, false }) {
            check(!new GuestLaunchSpec("/rootfs", "/bin/sh", null, fakeRoot, "a\0b", false, null).valid,
                "NUL in username");
        }
    }

    public static void main(String[] args) {
        testSnapshot();
        testRuntimeDir();
        testUser();
        System.out.println("GuestLaunchSpecTest passed");
    }
}
