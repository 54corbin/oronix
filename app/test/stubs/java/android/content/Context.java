package android.content;

import android.content.pm.ApplicationInfo;
import android.content.res.AssetManager;

public class Context {
    private final ApplicationInfo info = new ApplicationInfo();

    public Context getApplicationContext() { return this; }
    public ApplicationInfo getApplicationInfo() { return info; }
    public native AssetManager getAssets();
}
