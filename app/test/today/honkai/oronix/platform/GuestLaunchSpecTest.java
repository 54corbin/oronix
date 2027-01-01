package today.honkai.oronix.platform;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

public final class GuestLaunchSpecTest {
    private static final GuestLaunchSpec.Endpoints EMPTY = new GuestLaunchSpec.Endpoints(null, null, null, null);
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GuestLaunchSpec spec(String... binds) {
        return GuestLaunchSpec.forSession("/rootfs", "/bin/sh", binds, false, "alice", true, EMPTY);
    }

    private static void testSnapshot() {
        String[] binds = { "/a:/run/user/0:rw", "/tools:/run/oronix/usb-tools/:ro", "/work///" };
        Supplier<String> source = () -> { throw new AssertionError("display read during construction"); };
        GuestLaunchSpec launch = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", binds, false, "alice", true, new GuestLaunchSpec.Endpoints(null, null, null, source));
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
        check(!invalid.valid && invalid.preparedBinds != null, "embedded NUL in last retained slot");
        check(spec((String[]) null).preparedBinds.isEmpty() && spec().preparedBinds.isEmpty(), "no binds");
    }

    private static void testRuntimeDir() {
        for (String suffix : new String[] { "", ":rw", "///", "/:rw" }) {
            GuestLaunchSpec launch = spec("/first:/run/user/0" + suffix,
                "/sock:/run/user/0/wayland-0:ro", "/second:/run/user/0");
            check("/first".equals(launch.runtimeHostDir), "first writable runtime " + suffix);
            check(launch.preparedBinds.equals(List.of("/first:/run/user/0" + suffix, "/sock:/run/user/0/wayland-0:ro")),
                "deduplicate exact runtime binds while preserving subpaths " + suffix);
        }
        GuestLaunchSpec roFirst = spec("/first:/run/user/0:ro", "/second:/run/user/0:rw");
        check(roFirst.runtimeHostDir == null && roFirst.preparedBinds.equals(List.of("/first:/run/user/0:ro")),
            "read-only runtime takes precedence and drops shadowed bind");
        GuestLaunchSpec bareFirst = spec("/run/user/0", "/second:/run/user/0:rw");
        check(bareFirst.runtimeHostDir == null && bareFirst.preparedBinds.equals(List.of("/run/user/0")),
            "bare runtime takes precedence and drops shadowed bind");
        check(spec("/a:/run/user/00", "/b:/run/user/0/bus").runtimeHostDir == null,
            "runtime requires an exact guest");
        String[] malformed = { ":/run/user/0", "relative:host:/run/user/0", "/a:/run/user/0:",
            "/b:/run/user/0:RO", "/c:/run/user/0:bad", "/d:/run/user/0:rw:ro" };
        check(spec(malformed).runtimeHostDir == null, "invalid runtime bind");
        GuestLaunchSpec relative = spec("relative:host:/run/user/0", "relative:/run/user/0:rw");
        String expectedRel = new File("relative").getAbsolutePath();
        check(expectedRel.equals(relative.runtimeHostDir)
            && relative.preparedBinds.equals(List.of("relative:host:/run/user/0", "relative:/run/user/0:rw")),
            "resolve relative runtime host to absolute path while keeping raw -b");
        for (String host : new String[] { "/" + "a".repeat(4063), "/" + "文本".repeat(676) + "aaa🍉" }) {
            check(host.getBytes(StandardCharsets.UTF_8).length == 4064, "test fixture exact 4064 UTF-8 bytes");
            check(host.equals(spec(host + ":/run/user/0:rw").runtimeHostDir), "4064 UTF-8 bytes");
            check(spec(host + "a:/run/user/0", "/next:/run/user/0").runtimeHostDir == null,
                "oversized first host takes precedence");
        }
        int cwdBytes = new File("x").getAbsolutePath().getBytes(StandardCharsets.UTF_8).length;
        String oversizedRel = "x".repeat(Math.max(1, 4066 - cwdBytes));
        check(spec(oversizedRel + ":/run/user/0:rw", "/next:/run/user/0").runtimeHostDir == null,
            "length check applies after resolving relative runtime path");
    }

    private static void testUser() {
        GuestLaunchSpec alice = spec();
        check(alice.valid && "alice".equals(alice.effectiveUsername) && "/home/alice".equals(alice.homePath),
            "non-root home");
        for (String user : new String[] { null, "" }) {
            GuestLaunchSpec empty = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", null, false, user, false, EMPTY);
            check(empty.valid && empty.effectiveUsername.isEmpty() && "/root".equals(empty.homePath),
                "no non-root username");
        }
        for (String user : new String[] { "root", "guest", "nobody", " alice", "alice ", " ", "Bad/user",
                "1name", "a".repeat(33) }) {
            check(!GuestLaunchSpec.forSession("/rootfs", "/bin/sh", null, false, user, false, EMPTY).valid,
                "accepted invalid username " + user);
            GuestLaunchSpec root = GuestLaunchSpec.forSession("/rootfs", "/bin/sh", null, true, user, false, EMPTY);
            check(root.valid && root.effectiveUsername.isEmpty() && "/root".equals(root.homePath)
                && root.writablePaths.isEmpty(), "fake root ignores username " + user);
        }
        for (boolean fakeRoot : new boolean[] { true, false }) {
            check(!GuestLaunchSpec.forSession("/rootfs", "/bin/sh", null, fakeRoot, "a\0b", false, EMPTY).valid,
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
