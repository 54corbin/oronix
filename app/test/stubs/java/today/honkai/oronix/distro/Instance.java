package today.honkai.oronix.distro;

import java.util.Map;

public class Instance {
    public static final class AppOverride { public String extraEnv; }

    public final Map<String, AppOverride> appOverrides = Map.of();
    public final String name = "Test instance", extraEnv = "";
    public String shell = "/bin/bash";
    public AppCatalog.LinuxApp app;
    public final String id = "terminal-test";
}
