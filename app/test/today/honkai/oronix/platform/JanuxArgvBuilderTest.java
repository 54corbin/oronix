package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class JanuxArgvBuilderTest {
    private static final GuestLaunchSpec.Endpoints EMPTY = new GuestLaunchSpec.Endpoints(null, null, null, null);
    private static final String JANUX = "/lib/libjanux.so";
    private static final String ROOTFS = "/data/rootfs";
    private static final String SHELL = "/bin/sh";
    private static int passed;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        passed++;
    }

    /** Check the entire argument vector, including binds and ordered Box64 candidates. */
    private static void checkArgv(String[] actual, String[] binds, String... args) {
        List<String> expected = new ArrayList<>();
        for (String arg : args) {
            if (arg.equals("--")) {
                for (String bind : binds) Collections.addAll(expected, "-b", bind);
                Collections.addAll(expected,
                    "--binfmt", "x86_64=box64",
                    "--binfmt", "x86_64=/usr/local/bin/box64",
                    "--binfmt", "x86_64=/usr/bin/box64",
                    "--binfmt", "x86_64=/root/.nix-profile/bin/box64",
                    "--binfmt", "x86_64=/run/current-system/sw/bin/box64");
            }
            expected.add(arg);
        }
        check(actual != null && expected.equals(Arrays.asList(actual)),
            "Expected " + expected + ", got " + Arrays.toString(actual));
    }

    private static GuestLaunchSpec spec(String[] binds, boolean fakeRoot, String username) {
        return GuestLaunchSpec.forSession(ROOTFS, SHELL, binds, fakeRoot, username, false, EMPTY);
    }

    private static void testInvalidInputs() {
        GuestLaunchSpec valid = spec(null, true, null);
        check(JanuxArgvBuilder.build(JANUX, null, "id") == null, "null spec");
        for (String bad : new String[] { null, "", "/bad\0path" }) {
            check(JanuxArgvBuilder.build(bad, valid, "id") == null, "janux path");
            GuestLaunchSpec rootfs = GuestLaunchSpec.forSession(bad, SHELL, null, true, null, false, EMPTY);
            GuestLaunchSpec shell = GuestLaunchSpec.forSession(ROOTFS, bad, null, true, null, false, EMPTY);
            check(JanuxArgvBuilder.build(JANUX, rootfs, "id") == null, "rootfs path");
            check(!shell.valid && JanuxArgvBuilder.build(JANUX, shell, "id") == null, "shell path");
        }
        check(JanuxArgvBuilder.build(JANUX, valid, "i\0d") == null, "NUL in cmd");
        check(JanuxArgvBuilder.build(JANUX, spec(null, true, "a\0b"), "id") == null, "NUL in user");
        GuestLaunchSpec nulBind = spec(new String[] { "/a:/b\0c" }, false, null);
        check(JanuxArgvBuilder.build(JANUX, nulBind, "id") == null, "NUL in bind");

        String[] ignored = { ":/work:rw", "/host:/work:RO", "/host:/work:rw:extra", "/host:/work:" };
        checkArgv(JanuxArgvBuilder.build(JANUX, spec(ignored, false, null), "id"), ignored,
            JANUX, "--try-cwd", "/", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/root", "-w", "/mnt",
            "--", ROOTFS, SHELL, "-lc", "id");
    }

    private static void testDirect() {
        String[] binds = {"/rt:/run/user/0", "/data:/work:rw"};
        GuestLaunchSpec direct = GuestLaunchSpec.forDirect(ROOTFS, binds, false, "alice");
        check(direct.valid && direct.shellPath == null && !direct.usbSdlHid && direct.endpoints == null,
            "direct spec defaults");
        String[] args = {"/bin/daemon", "--name", "two words", "", "$HOME; 'literal'"};
        checkArgv(JanuxArgvBuilder.buildDirect(JANUX, direct, args), binds,
            JANUX, "--try-cwd", "/home/alice", "--state-dir", "/rt/.sysv", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/alice", "-w", "/mnt",
            "-w", "/work", "--", ROOTFS, "/bin/daemon", "--name", "two words", "", "$HOME; 'literal'");
        for (String cmd : new String[] {null, "id"}) {
            check(JanuxArgvBuilder.build(JANUX, direct, cmd) == null, "login accepted direct spec");
        }
        check(JanuxArgvBuilder.buildDirect(JANUX, null, args) == null, "direct null spec");
        for (String bad : new String[] {null, "", "/bad\0path"}) {
            check(JanuxArgvBuilder.buildDirect(bad, direct, args) == null, "direct janux path");
            check(!GuestLaunchSpec.forDirect(bad, null, true, null).valid, "direct rootfs path");
        }
        for (GuestLaunchSpec bad : new GuestLaunchSpec[] {
                GuestLaunchSpec.forDirect(ROOTFS, null, false, "guest"),
                GuestLaunchSpec.forDirect(ROOTFS, null, true, "a\0b"),
                GuestLaunchSpec.forDirect(ROOTFS, new String[] {"/bad\0bind"}, true, null)}) {
            check(!bad.valid && JanuxArgvBuilder.buildDirect(JANUX, bad, args) == null, "invalid direct spec");
        }
        for (String[] bad : new String[][] {null, {}, {null}, {""}, {"b\0in"}, {"bin", null}, {"bin", "a\0b"}}) {
            check(JanuxArgvBuilder.buildDirect(JANUX, direct, bad) == null, "invalid argv " + Arrays.toString(bad));
        }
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
        checkArgv(JanuxArgvBuilder.build(JANUX, spec(raw, true, "office"), "echo ok"), raw,
            JANUX, "--fake-root", "--try-cwd", "/", "--state-dir", "/data/rt/.sysv",
            "--", ROOTFS, SHELL, "-lc", "echo ok");
        GuestLaunchSpec bash = GuestLaunchSpec.forSession(ROOTFS, "/bin/bash", raw, false, "office", false, EMPTY);
        checkArgv(JanuxArgvBuilder.build(JANUX, bash, "wps"), raw,
            JANUX, "--try-cwd", "/home/office", "--state-dir", "/data/rt/.sysv", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/office", "-w", "/mnt",
            "-w", "/work", "-w", "/sdcard", "-w", "/opt/myproj", "-w", "/home/shared",
            "--", ROOTFS, "/bin/bash", "-lc", "wps");
    }

    private static void testRuntimePrecedence() {
        for (String first : List.of("/first:/run/user/0:ro", "/run/user/0", "/" + "a".repeat(4064) + ":/run/user/0")) {
            String[] binds = {first, "/second:/run/user/0:rw"};
            checkArgv(JanuxArgvBuilder.build(JANUX, spec(binds, true, null), null), new String[] {first},
                JANUX, "--fake-root", "--try-cwd", "/", "--", ROOTFS, SHELL, "-l");
        }
        String[] dupWritable = {"/first:/run/user/0:rw", "/sock:/run/user/0/wayland-0:ro", "/second:/run/user/0:rw"};
        checkArgv(JanuxArgvBuilder.build(JANUX, spec(dupWritable, false, "alice"), "id"),
            new String[] {"/first:/run/user/0:rw", "/sock:/run/user/0/wayland-0:ro"},
            JANUX, "--try-cwd", "/home/alice", "--state-dir", "/first/.sysv", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/alice", "-w", "/mnt",
            "--", ROOTFS, SHELL, "-lc", "id");
        String[] relBind = {"rel-rt:/run/user/0:rw"};
        String absState = new java.io.File("rel-rt").getAbsolutePath() + "/.sysv";
        checkArgv(JanuxArgvBuilder.build(JANUX, spec(relBind, true, null), "id"), relBind,
            JANUX, "--fake-root", "--try-cwd", "/", "--state-dir", absState,
            "--", ROOTFS, SHELL, "-lc", "id");
    }

    private static void testLoginAndHome() {
        for (String cmd : new String[] { null, "" }) {
            checkArgv(JanuxArgvBuilder.build(JANUX, spec(null, false, null), cmd), new String[0],
                JANUX, "--try-cwd", "/", "--ro-root",
                "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/root", "-w", "/mnt",
                "--", ROOTFS, SHELL, "-l");
        }
        for (String username : new String[] { "root", "guest", " alice", "Bad/user", "1name", "a".repeat(33) }) {
            check(JanuxArgvBuilder.build(JANUX, spec(null, false, username), null) == null,
                "invalid username " + username);
        }
    }

    private static void testWritableLimit() {
        String[] raw = new String[128];
        for (int i = 1; i <= 125; i++) raw[i - 1] = "/host/d" + i + ":/custom/d" + i;
        raw[125] = "/host/rt:/run/user/0:rw";
        raw[126] = "/run/oronix/api-tools";
        raw[127] = "/host/usb:/run/oronix/usb-tools:ro";
        String[] argv = JanuxArgvBuilder.build(JANUX, spec(raw, false, "alice"), "true");
        List<String> expected = new ArrayList<>(Arrays.asList(
            JANUX, "--try-cwd", "/home/alice", "--state-dir", "/host/rt/.sysv", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/alice", "-w", "/mnt"));
        for (int i = 1; i <= 123; i++) Collections.addAll(expected, "-w", "/custom/d" + i);
        Collections.addAll(expected, "--", ROOTFS, SHELL, "-lc", "true");
        checkArgv(argv, raw, expected.toArray(new String[0]));
        check(argv.length == 533, "maximum JNI argument count");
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
        checkArgv(JanuxArgvBuilder.build(JANUX, spec(raw, false, "office"), "vulkaninfo"), raw,
            JANUX, "--try-cwd", "/home/office", "--ro-root",
            "-w", "/tmp", "-w", "/var/tmp", "-w", "/run/user/0", "-w", "/home/office", "-w", "/mnt",
            "-w", "/opt/rw_dir", "-w", "/bare", "-w", "/nix2", "-w", "/etc2", "-w", "/tmp2", "-w", "/home/office2",
            "--", ROOTFS, SHELL, "-lc", "vulkaninfo");
    }

    public static void main(String[] args) {
        testInvalidInputs();
        testDirect();
        testFakeRootAndNonRoot();
        testRuntimePrecedence();
        testLoginAndHome();
        testWritableLimit();
        testOptionsAndPrefixBoundaries();
        System.out.println("JanuxArgvBuilderTest: all " + passed + " checks passed");
    }
}
