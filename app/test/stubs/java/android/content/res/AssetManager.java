package android.content.res;

import java.io.IOException;
import java.io.InputStream;

public class AssetManager {
    public native InputStream open(String path) throws IOException;
}
