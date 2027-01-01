package today.honkai.oronix.platform;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import today.honkai.oronix.core.GuestConfigLogic;

public final class SessionResourceStackTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expect(List<String> actual, String... expected) {
        check(actual.equals(Arrays.asList(expected)), "expected " + Arrays.toString(expected) + ", saw " + actual);
    }

    private static SessionResourceStack.Resource resource(List<String> closed, String name, String... binds) {
        return new SessionResourceStack.Resource() {
            @Override public void contributeBinds(List<String> out) { out.addAll(Arrays.asList(binds)); }
            @Override public void close() { closed.add(name); }
        };
    }

    private static void fullSession() {
        List<String> closed = new ArrayList<>();
        SessionResourceStack stack = new SessionResourceStack();
        stack.pushCleanup(() -> closed.add("runtimeId"));
        stack.push(resource(closed, "runtime", "/run/user/0"));
        stack.push(resource(closed, "wayland", "wayland-0", "zink", "vgbm"));
        stack.push(resource(closed, "pulse", "pulse-cookie"));
        stack.openOptional(() -> {
            stack.pushCleanup(() -> closed.add("release gamepad"));
            stack.pushCleanup(() -> closed.add("delete vinput"));
            return resource(closed, "gamepad", "/dev/input", "/run/udev/data");
        });
        stack.openOptional(() -> resource(closed, "usb", "usb.sock", "usb-tools", "vtty"));
        stack.push(resource(closed, "storage", "/mnt/.android-storage", "/mnt/usb"));
        stack.push(resource(closed, "api", "api.sock"));

        List<String> binds = new ArrayList<>(List.of("nix", "ssh", "gpu"));
        stack.collectBinds(binds);
        expect(binds, "nix", "ssh", "gpu", "/run/user/0", "wayland-0", "zink", "vgbm",
            "pulse-cookie", "/dev/input", "/run/udev/data", "usb.sock", "usb-tools", "vtty",
            "/mnt/.android-storage", "/mnt/usb", "api.sock");
        check(closed.isEmpty(), "binds collected while all resources are live");

        stack.pushCleanup(() -> closed.add("kill orphans"));
        stack.pushCleanup(() -> closed.add("portal"));
        stack.pushCleanup(() -> closed.add("xwayland"));
        stack.pushCleanup(() -> closed.add("vtty"));
        stack.close();
        stack.close();
        expect(closed, "vtty", "xwayland", "portal", "kill orphans", "api", "storage", "usb",
            "gamepad", "delete vinput", "release gamepad", "pulse", "wayland", "runtime", "runtimeId");
    }

    private static void phaseOneFailure() {
        List<String> closed = new ArrayList<>();
        RuntimeException failure = new RuntimeException("register USB");
        try (SessionResourceStack stack = new SessionResourceStack()) {
            stack.pushCleanup(() -> closed.add("runtimeId"));
            stack.push(resource(closed, "gamepad"));
            stack.openOptional(() -> {
                stack.pushCleanup(() -> closed.add("delete vusb"));
                throw failure;
            });
            stack.pushCleanup(() -> closed.add("kill orphans"));
            stack.pushCleanup(() -> closed.add("portal"));
            throw new AssertionError("registration failure lost");
        } catch (RuntimeException e) {
            check(e == failure, "original registration error");
        }
        expect(closed, "delete vusb", "gamepad", "runtimeId");
    }

    private static void bindTargets() {
        for (String mode : List.of("", ":ro", ":rw", "/", "//:ro", "///:rw")) {
            String[] user = {null, "/run/user/0/", "/user:/run/user/0" + mode};
            List<String> system = new ArrayList<>();
            check(SessionResourceStack.reserveUserRuntime(system, user), "user runtime override " + mode);
            expect(Arrays.asList(SessionResourceStack.mergeBinds(system, user)), user[2]);
        }
        for (String invalid : List.of("/run/user/0/", ":/run/user/0", "relative:host:/run/user/0", "/a:/run/user/0:",
                "/a:/run/user/0:RO", "/b:/run/user/0:rw:ro", "/c:/run/user/0:other", "/d\0:/run/user/0")) {
            String[] user = {invalid};
            List<String> system = new ArrayList<>();
            check(!SessionResourceStack.reserveUserRuntime(system, user), "invalid runtime bind " + invalid);
            check(SessionResourceStack.mergeBinds(system, user).length == 0, "merged invalid runtime bind " + invalid);
        }
        String[] crowded = new String[GuestConfigLogic.MAX_BINDS + 2];
        for (int i = 0; i < crowded.length - 2; i++) crowded[i] = "/dir:/mnt/" + i;
        crowded[crowded.length - 2] = "/first:/run/user/0:ro";
        crowded[crowded.length - 1] = "/second:/run/user/0";
        List<String> system = new ArrayList<>();
        check(SessionResourceStack.reserveUserRuntime(system, crowded), "custom runtime wins before acquisition");
        String[] merged = SessionResourceStack.mergeBinds(system, crowded);
        check(merged.length == GuestConfigLogic.MAX_BINDS && "/first:/run/user/0:ro".equals(merged[0]),
            "user runtime survives a full bind table");
        check(!SessionResourceStack.hasBindGuest(new String[]{"/a:relative", "relative"}, "relative"),
            "relative guest");
        check(!SessionResourceStack.hasBindGuest(new String[]{"/a:/:rw", "///"}, "/"), "root guest");
        String[] binds = {"/sock:/run/user/0/wayland-0", "/tools:/run/oronix/usb-tools///:ro"};
        check(!SessionResourceStack.reserveUserRuntime(new ArrayList<>(), binds), "nested socket does not override runtime");
        check(SessionResourceStack.hasBindGuest(binds, "/run/oronix/usb-tools"), "read-only tools bind");
        check(!SessionResourceStack.hasBindGuest(binds, "/run/oronix/vtty"), "tools alone do not enable vtty");
    }

    private static void phaseTwoFailure() {
        List<String> closed = new ArrayList<>();
        RuntimeException failure = new RuntimeException("open vtty");
        try (SessionResourceStack stack = new SessionResourceStack()) {
            stack.pushCleanup(() -> closed.add("runtimeId"));
            stack.push(resource(closed, "runtime"));
            stack.push(resource(closed, "usb"));
            stack.collectBinds(new ArrayList<>());
            stack.pushCleanup(() -> closed.add("kill orphans"));
            stack.pushCleanup(() -> closed.add("portal"));
            stack.pushCleanup(() -> closed.add("xwayland"));
            throw failure;
        } catch (RuntimeException e) {
            check(e == failure, "original daemon error");
        }
        expect(closed, "xwayland", "portal", "kill orphans", "usb", "runtime", "runtimeId");
    }

    private static void declinedRegistration() {
        List<String> closed = new ArrayList<>();
        try (SessionResourceStack stack = new SessionResourceStack()) {
            stack.push(resource(closed, "runtime", "/run/user/0"));
            SessionResourceStack.Resource gamepad = stack.openOptional(() -> {
                stack.pushCleanup(() -> closed.add("release gamepad"));
                stack.pushCleanup(() -> closed.add("delete vinput"));
                return null;
            });
            check(gamepad == null, "declined gamepad is inactive");
            expect(closed, "delete vinput", "release gamepad");
            stack.push(resource(closed, "usb", "/run/udev/data", "/sys/dev/char"));
            List<String> binds = new ArrayList<>();
            stack.collectBinds(binds);
            expect(binds, "/run/user/0", "/run/udev/data", "/sys/dev/char");
        }
        expect(closed, "delete vinput", "release gamepad", "usb", "runtime");
    }

    private static void cleanupFailures() {
        List<String> closed = new ArrayList<>();
        IOException first = new IOException("daemon");
        Error second = new AssertionError("orphans");
        RuntimeException third = new RuntimeException("usb");
        SessionResourceStack stack = new SessionResourceStack();
        stack.pushCleanup(() -> closed.add("runtimeId"));
        stack.pushCleanup(() -> { closed.add("usb"); throw third; });
        stack.pushCleanup(() -> { closed.add("kill orphans"); throw second; });
        stack.pushCleanup(() -> closed.add("portal"));
        stack.push(() -> { closed.add("xwayland"); throw first; });
        try {
            stack.close();
            throw new AssertionError("cleanup failure lost");
        } catch (IllegalStateException e) {
            check("Instance cleanup failed".equals(e.getMessage()) && e.getCause() == first, "first failure");
            check(Arrays.equals(e.getSuppressed(), new Throwable[]{second, third}), "suppressed in close order");
        }
        stack.close();
        expect(closed, "xwayland", "portal", "kill orphans", "usb", "runtimeId");
    }

    private static void failedOptionalRollbackKeepsSlotBusy() {
        InstanceLifecycleState<Object> sessions = new InstanceLifecycleState<>();
        sessions.beginStart("A");
        SessionResourceStack stack = new SessionResourceStack();
        RuntimeException failure = new RuntimeException("release gamepad");
        RuntimeException later = new RuntimeException("release runtimeId");
        stack.pushCleanup(() -> { throw later; });
        try {
            stack.openOptional(() -> {
                stack.pushCleanup(() -> { throw failure; });
                return null;
            });
            throw new AssertionError("startup must abort");
        } catch (IllegalStateException expected) {
            try {
                stack.close();
                throw new AssertionError("failed rollback must reach failCleanup");
            } catch (IllegalStateException e) {
                check(e.getCause() == failure && Arrays.equals(e.getSuppressed(), new Throwable[]{later}),
                    "rollback reports failures from both drains");
                sessions.failCleanup("A", null, e);
            } finally {
                sessions.abortStart("A");
            }
        }
        check(sessions.beginStart("A") == null && !sessions.tryBeginMutation("A"), "busy slot retained");
        stack.close();
    }

    public static void main(String[] args) {
        fullSession();
        bindTargets();
        phaseOneFailure();
        phaseTwoFailure();
        declinedRegistration();
        cleanupFailures();
        failedOptionalRollbackKeepsSlotBusy();
        System.out.println("SessionResourceStackTest: 7 passed");
    }
}
