package today.honkai.oronix.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Pure-JVM loader, validator, and command builder for standalone POSIX shell scripts packaged
 * under {@code app/assets/scripts/{bin,tpl}/} and synced into guest {@code /etc/oronix/scripts/}.
 *
 * <p>Keeps zero {@code android.*} references so host-side tests run directly on standard JDK 11+.
 */
public final class GuestScriptAssets {
    public static final String GUEST_SCRIPTS_DIR = "/etc/oronix/scripts";
    public static final String SUBDIR_BIN = "bin";
    public static final String SUBDIR_TPL = "tpl";

    private static final Pattern VALID_SCRIPT_NAME =
        Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}\\.sh$");

    public interface AssetSource {
        InputStream open(String relPath) throws IOException;
        List<String> list(String subdir) throws IOException;
    }

    private static final class Holder {
        final AssetSource source;
        final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, List<String>> listCache = new ConcurrentHashMap<>();

        Holder(AssetSource source) {
            this.source = source;
        }
    }

    private static volatile Holder holder;
    private static volatile boolean autoHostTried;

    private GuestScriptAssets() {}

    static boolean isInitialized() {
        return holder != null;
    }

    public static synchronized void init(AssetSource source) {
        holder = (source != null) ? new Holder(source) : null;
        if (source == null) {
            autoHostTried = false;
        }
    }

    public static synchronized void initFromDirectory(File scriptsRoot) {
        init(new AssetSource() {
            @Override
            public InputStream open(String relPath) throws IOException {
                if (scriptsRoot == null) {
                    throw new IOException("Script root directory is null");
                }
                return new FileInputStream(new File(scriptsRoot, relPath));
            }

            @Override
            public List<String> list(String subdir) {
                if (scriptsRoot == null || subdir == null) {
                    return Collections.emptyList();
                }
                File dir = new File(scriptsRoot, subdir);
                if (!dir.isDirectory()) {
                    return Collections.emptyList();
                }
                File[] files = dir.listFiles();
                if (files == null || files.length == 0) {
                    return Collections.emptyList();
                }
                List<String> names = new ArrayList<>();
                for (File f : files) {
                    if (f != null && f.isFile() && f.getName().endsWith(".sh")) {
                        names.add(f.getName());
                    }
                }
                Collections.sort(names);
                return Collections.unmodifiableList(names);
            }
        });
    }

    private static Holder ensureInitialized() {
        Holder h = holder;
        if (h != null || autoHostTried) return h;
        synchronized (GuestScriptAssets.class) {
            h = holder;
            if (h != null || autoHostTried) return h;
            autoHostTried = true;
            File hostDir = new File("app/assets/scripts");
            if (hostDir.isDirectory()) {
                initFromDirectory(hostDir);
                h = holder;
            }
            return h;
        }
    }

    public static boolean isValidScriptName(String name) {
        if (name == null || name.isEmpty() || name.contains("..")) return false;
        return VALID_SCRIPT_NAME.matcher(name).matches();
    }

    public static boolean isValidRelPath(String relPath) {
        if (relPath == null) return false;
        String name;
        if (relPath.startsWith(SUBDIR_BIN + "/")) {
            name = relPath.substring(SUBDIR_BIN.length() + 1);
        } else if (relPath.startsWith(SUBDIR_TPL + "/")) {
            name = relPath.substring(SUBDIR_TPL.length() + 1);
        } else {
            return false;
        }
        return isValidScriptName(name);
    }

    public static String load(String relPath) {
        if (!isValidRelPath(relPath)) {
            throw new IllegalArgumentException("Invalid script asset path: " + relPath);
        }
        Holder h = ensureInitialized();
        if (h == null) {
            throw new IllegalStateException("GuestScriptAssets not initialized");
        }
        String cached = h.cache.get(relPath);
        if (cached != null) return cached;
        String text = readUtf8(h.source, relPath);
        String prev = h.cache.putIfAbsent(relPath, text);
        return prev != null ? prev : text;
    }

    public static List<String> listBinScripts() {
        return listSubdir(SUBDIR_BIN);
    }

    public static List<String> listTplScripts() {
        return listSubdir(SUBDIR_TPL);
    }

    public static String guestBinPath(String scriptName) {
        if (!isValidScriptName(scriptName)) {
            throw new IllegalArgumentException("Invalid guest script name: " + scriptName);
        }
        return GUEST_SCRIPTS_DIR + "/" + scriptName;
    }

    public static String buildExecCmd(String scriptName, List<String> args) {
        String path = guestBinPath(scriptName);
        StringBuilder sb = new StringBuilder();
        sb.append("exec /bin/sh ").append(GuestConfigLogic.shQuote(path));
        if (args != null) {
            for (String arg : args) {
                if (arg == null || arg.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("Invalid guest script argument");
                }
                sb.append(' ').append(GuestConfigLogic.shQuote(arg));
            }
        }
        sb.append('\n');
        return sb.toString();
    }

    private static List<String> listSubdir(String subdir) {
        Holder h = ensureInitialized();
        if (h == null) {
            throw new IllegalStateException("GuestScriptAssets not initialized");
        }
        List<String> cached = h.listCache.get(subdir);
        if (cached != null) return cached;
        List<String> raw;
        try {
            raw = h.source.list(subdir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to list guest script assets in " + subdir, e);
        }
        Set<String> sorted = new TreeSet<>();
        if (raw != null) {
            for (String name : raw) {
                if (isValidScriptName(name)) {
                    sorted.add(name);
                }
            }
        }
        List<String> result = sorted.isEmpty()
            ? Collections.emptyList()
            : Collections.unmodifiableList(new ArrayList<>(sorted));
        List<String> prev = h.listCache.putIfAbsent(subdir, result);
        return prev != null ? prev : result;
    }

    private static String readUtf8(AssetSource source, String relPath) {
        try (InputStream in = source.open(relPath)) {
            if (in == null) {
                throw new IllegalStateException("Missing guest script asset: " + relPath);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read guest script asset: " + relPath, e);
        }
    }
}
