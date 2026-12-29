package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class JanuxArgvBuilderTest {
    private static final String JANUX = "/lib/libjanux.so";
    private static final String ROOTFS = "/data/rootfs";
    private static final String SHELL = "/bin/sh";
    private static int passed;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        passed++;
    }

    /** Check the entire argument vector, including each original bind just before the separator. */
    private static void checkArgv(String[] actual, String[] binds, String... args) {
        List<String> expected = new ArrayList<>();
        for (String arg : args) {
            if (arg.equals("--")) {
                for (String bind : binds) Collections.addAll(expected, "-b", bind);
            }
            expected.add(arg);
        }
        check(actual != null && expected.equals(Arrays.asList(actual)),
            "Expected " + expected + ", got " + Arrays.toString(actual));
    }

    private static void testPrepareBinds() {
        String[] empty = {};
        check(JanuxArgvBuilder.prepareBinds(null).length == 0, "null binds");
        check(JanuxArgvBuilder.prepareBinds(empty) != empty, "fresh empty snapshot");
        String[] raw = { "/a:/run/oronix/usb-tools:ro" };
        String[] launchBinds = JanuxArgvBuilder.prepareBinds(raw);
        raw[0] = "/b:/other";
        check(Arrays.equals(launchBinds, new String[] { "/a:/run/oronix/usb-tools:ro" }), "snapshot isolation");
        checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "id", launchBinds, true, null),
            launchBinds, JANUX, "--append-path", "/run/oronix/usb-tools", "--", ROOTFS, SHELL, "-lc", "id");

        raw = new String[130];
        raw[0] = "/first";
        raw[1] = "";
        raw[127] = "/last";
        raw[128] = "/too-late";
        raw[129] = "/ignored\0";
        check(Arrays.equals(JanuxArgvBuilder.prepareBinds(raw), new String[] { "/first", "/last" }),
            "truncate before filtering null and empty entries");
        raw[127] = "/bad\0bind";
        check(JanuxArgvBuilder.prepareBinds(raw) == null, "reject embedded NUL in retained bind");
    }

    private static void testInvalidInputs() {
        String[] binds = JanuxArgvBuilder.prepareBinds(new String[] { "/work" });
        for (String bad : new String[] { null, "", "/bad\0path" }) {
            check(JanuxArgvBuilder.build(bad, ROOTFS, SHELL, "id", binds, true, null) == null, "janux path");
            check(JanuxArgvBuilder.build(JANUX, bad, SHELL, "id", binds, true, null) == null, "rootfs path");
            check(JanuxArgvBuilder.build(JANUX, ROOTFS, bad, "id", binds, true, null) == null, "shell path");
        }
        check(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "i\0d", binds, true, null) == null, "NUL in cmd");
        check(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "id", binds, true, "a\0b") == null, "NUL in user");
        binds[0] = "/a:/b\0c";
        check(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "id", binds, false, null) == null, "NUL in bind");

        String[] ignored = {
            "/a:/run/oronix", "/b:/run/oronix/usb-tools-extra:ro", "/c:/run/oronix/api-tools/sub",
            ":/run/oronix/usb-tools:ro", ":/run/oronix/api-tools", ":/work:rw",
            "/d:/run/oronix/api-tools:RO", "/e:/run/oronix/usb-tools:rw:extra", "/f:/run/oronix/api-tools:"
        };
        checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "id",
            JanuxArgvBuilder.prepareBinds(ignored), false, null), ignored,
            JANUX, "--no-fake-root", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/root", "-w", "/mnt",
            "--", ROOTFS, SHELL, "-lc", "id");
    }

    private static void testFakeRootAndNonRoot() {
        String[] raw = {
            "/data/nix:/nix", "/data/rt:/run/user/0", "/data/vinput:/dev/input", "/data/vusb:/dev/bus/usb",
            "/data/syschar:/sys/dev/char", "/data/sysusb:/sys/bus/usb/devices", "/data/udev:/run/udev/data",
            "/data/etc_ov:/etc/custom", "/data/usr_ov:/usr/local", "/data/root_ov:/root/.ssh",
            "/storage/emulated/0:/mnt/sdcard", "/data/usb-storage:/mnt/usb", "/storage:/mnt/.android-storage",
            "/data/ssh:/home/office/.ssh", "/data/tmp_sub:/tmp/sub", "/storage/emulated/0/Work:/work",
            "/storage/emulated/0/Work2:/work/", "/storage/emulated/0:/sdcard/",
            "/storage/emulated/0/App:/opt/myproj", "/storage/emulated/0/Shared:/home/shared",
            "/data/bad1:/", "/data/bad2:relative", "/data/bad3:/work/../etc", "/data/bad4:/work/.",
            "/proc", "/bin", "/sbin", "/lib", "/lib64", "/var/tmp/sub", "/work/./sub", "/work/..",
            "/data/api:/run/oronix/api-tools///:ro", "/data/usb:/run/oronix/usb-tools/:rw"
        };
        checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "echo ok",
            JanuxArgvBuilder.prepareBinds(raw), true, "office"), raw,
            JANUX, "--append-path", "/run/oronix/usb-tools", "--append-path", "/run/oronix/api-tools",
            "--", ROOTFS, SHELL, "-lc", "echo ok");
        checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, "/bin/bash", "wps",
            JanuxArgvBuilder.prepareBinds(raw), false, "office"), raw,
            JANUX, "--no-fake-root", "--user", "office", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/office", "-w", "/mnt",
            "-w", "/work", "-w", "/sdcard", "-w", "/opt/myproj", "-w", "/home/shared",
            "--append-path", "/run/oronix/usb-tools", "--append-path", "/run/oronix/api-tools",
            "--", ROOTFS, "/bin/bash", "-lc", "wps");
    }

    private static void testLoginAndHome() {
        for (String cmd : new String[] { null, "" }) {
            String[] binds = JanuxArgvBuilder.prepareBinds(null);
            checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, cmd, binds, false, null), binds,
                JANUX, "--no-fake-root", "--ro-root",
                "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/root", "-w", "/mnt",
                "--", ROOTFS, SHELL, "-l");
        }
        for (String username : new String[] { "root", "Bad/user", "1name", "a".repeat(33) }) {
            String[] binds = JanuxArgvBuilder.prepareBinds(null);
            checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, null, binds, false, username), binds,
                JANUX, "--no-fake-root", "--user", username, "--ro-root",
                "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/root", "-w", "/mnt",
                "--", ROOTFS, SHELL, "-l");
        }
    }

    private static void testWritableLimit() {
        String[] raw = new String[128];
        for (int i = 1; i <= 126; i++) raw[i - 1] = "/host/d" + i + ":/custom/d" + i;
        raw[126] = "/run/oronix/api-tools";
        raw[127] = "/host/usb:/run/oronix/usb-tools:ro";
        String[] argv = JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "true",
            JanuxArgvBuilder.prepareBinds(raw), false, "alice");
        List<String> expected = new ArrayList<>(Arrays.asList(
            JANUX, "--no-fake-root", "--user", "alice", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/alice", "-w", "/mnt"));
        for (int i = 1; i <= 123; i++) Collections.addAll(expected, "-w", "/custom/d" + i);
        Collections.addAll(expected, "--append-path", "/run/oronix/usb-tools", "--append-path", "/run/oronix/api-tools",
            "--", ROOTFS, SHELL, "-lc", "true");
        checkArgv(argv, raw, expected.toArray(new String[0]));
    }

    private static void testOptionsAndPrefixBoundaries() {
        String[] raw = {
            "/data/api-tools:/run/oronix/api-tools:ro", "/data/custom:/work:ro",
            "/data/custom2:/work_slash/:ro", "/data/custom3:/opt/rw_dir:rw",
            "/data/custom4:/opt/rw_dir/:rw", "/data/custom5:/etc/protected:rw",
            "/data/custom6:/opt/bad_opt:bad", "/data/custom7:/opt/empty_opt:",
            "/a:/upper:RO", "/b:/extra:rw:extra", "/bare///", "/c:/bare//:rw",
            "/nix2", "/etc2", "/tmp2", "/home/office2"
        };
        checkArgv(JanuxArgvBuilder.build(JANUX, ROOTFS, SHELL, "vulkaninfo",
            JanuxArgvBuilder.prepareBinds(raw), false, "office"), raw,
            JANUX, "--no-fake-root", "--user", "office", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/office", "-w", "/mnt",
            "-w", "/opt/rw_dir", "-w", "/bare", "-w", "/nix2", "-w", "/etc2", "-w", "/tmp2", "-w", "/home/office2",
            "--append-path", "/run/oronix/api-tools",
            "--", ROOTFS, SHELL, "-lc", "vulkaninfo");
    }

    public static void main(String[] args) {
        testPrepareBinds();
        testInvalidInputs();
        testFakeRootAndNonRoot();
        testLoginAndHome();
        testWritableLimit();
        testOptionsAndPrefixBoundaries();
        System.out.println("JanuxArgvBuilderTest: all " + passed + " checks passed");
    }
}
