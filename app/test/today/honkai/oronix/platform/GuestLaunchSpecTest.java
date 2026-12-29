package today.honkai.oronix.platform;

import java.util.Arrays;
import java.util.function.Supplier;

public final class GuestLaunchSpecTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GuestLaunchSpec spec(String[] binds) {
        return new GuestLaunchSpec("/rootfs", "/bin/sh", binds, false, "guest", true, null);
    }

    public static void main(String[] args) {
        String[] binds = { "/a:/work" };
        Supplier<String> source = () -> { throw new AssertionError("display read during construction"); };
        GuestLaunchSpec launch = new GuestLaunchSpec("/rootfs", "/bin/sh", binds, false, "guest", true, source);
        check(launch.displaySource == source, "display source replaced");
        check(spec(binds).displaySource == null, "null display source replaced");
        binds[0] = "/b:/work";
        check("/a:/work".equals(launch.preparedBinds[0]), "caller changed the snapshot");

        String[] slots = new String[129];
        slots[0] = "";
        slots[127] = "/last";
        slots[128] = "/too-late";
        check(Arrays.equals(spec(slots).preparedBinds, new String[] { "/last" }), "empty slots count toward 128");
        check(spec(new String[] { "/bad\0bind" }).preparedBinds == null, "embedded NUL");
        check(spec(null).preparedBinds.length == 0 && spec(new String[0]).preparedBinds.length == 0, "no binds");
        System.out.println("GuestLaunchSpecTest passed");
    }
}
