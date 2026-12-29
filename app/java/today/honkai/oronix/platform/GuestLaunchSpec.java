package today.honkai.oronix.platform;

/** Launch inputs with one bind snapshot shared by argv and envp. */
public final class GuestLaunchSpec {
    public final String rootfsPath;
    public final String shellPath;
    final String[] preparedBinds;
    public final boolean fakeRoot;
    public final String username;
    public final boolean usbSdlHid;

    public GuestLaunchSpec(String rootfsPath, String shellPath, String[] binds,
                           boolean fakeRoot, String username, boolean usbSdlHid) {
        this.rootfsPath = rootfsPath;
        this.shellPath = shellPath;
        this.preparedBinds = JanuxArgvBuilder.prepareBinds(binds);
        this.fakeRoot = fakeRoot;
        this.username = username;
        this.usbSdlHid = usbSdlHid;
    }
}
