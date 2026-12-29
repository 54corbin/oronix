package today.honkai.oronix.platform;

import java.util.function.Supplier;

/** Launch inputs with a shared bind snapshot and an optional live Xwayland display. */
public final class GuestLaunchSpec {
    public final String rootfsPath;
    public final String shellPath;
    final String[] preparedBinds;
    public final boolean fakeRoot;
    public final String username;
    public final boolean usbSdlHid;
    final Supplier<String> displaySource;

    public GuestLaunchSpec(String rootfsPath, String shellPath, String[] binds,
                           boolean fakeRoot, String username, boolean usbSdlHid,
                           Supplier<String> displaySource) {
        this.rootfsPath = rootfsPath;
        this.shellPath = shellPath;
        this.preparedBinds = JanuxArgvBuilder.prepareBinds(binds);
        this.fakeRoot = fakeRoot;
        this.username = username;
        this.usbSdlHid = usbSdlHid;
        this.displaySource = displaySource;
    }
}
