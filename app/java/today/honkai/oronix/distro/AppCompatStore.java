package today.honkai.oronix.distro;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;

/**
 * Hot-updatable app compatibility rules cache ({@code <filesDir>/app-recipes.json} + ETag),
 * seeded from APK asset {@code compat/app-recipes.json} and refreshed over HTTPS with GitHub mirror failover.
 */
public final class AppCompatStore {
    private static final Object LOCK = new Object();
    private static final String CACHE_FILE = "app-recipes.json";
    private static final String ETAG_FILE = "app-recipes.etag";
    private static volatile boolean loaded = false;

    private static final ExecutorService REFRESH_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OronixCompatRefresh");
        t.setDaemon(true);
        return t;
    });

    public enum RefreshOutcome {
        UPDATED,
        NOT_MODIFIED,
        FAILED
    }

    private AppCompatStore() {}

    private static File cacheFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CACHE_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    /** Returns the cached {@code app-recipes.json} mtime in epoch ms, or {@code 0L} when only bundled seed exists. */
    public static long lastUpdatedAtMs(Context ctx) {
        if (ctx == null) return 0L;
        synchronized (LOCK) {
            File cf = cacheFile(ctx.getApplicationContext());
            if (PosixFs.isValidRegularFile(cf, AppCompatLogic.MAX_JSON_BYTES)) {
                return Math.max(0L, cf.lastModified());
            }
            return 0L;
        }
    }

    /** Returns {@code true} when a valid downloaded {@code app-recipes.json} cache exists on disk. */
    public static boolean isUsingCachedCopy(Context ctx) {
        if (ctx == null) return false;
        synchronized (LOCK) {
            return PosixFs.isValidRegularFile(cacheFile(ctx.getApplicationContext()), AppCompatLogic.MAX_JSON_BYTES);
        }
    }

    /** Loads cached or bundled app compatibility rules into {@link DesktopEntryLogic} once per process. */
    public static AppCompatLogic.Rules ensureLoaded(Context ctx) {
        if (loaded || ctx == null) return DesktopEntryLogic.getActiveRules();
        synchronized (LOCK) {
            if (loaded) return DesktopEntryLogic.getActiveRules();
            AppCompatLogic.Rules rules = loadFromCacheOrAssetLocked(ctx.getApplicationContext());
            DesktopEntryLogic.setActiveRules(rules);
            loaded = true;
            return rules;
        }
    }

    private static AppCompatLogic.Rules loadFromCacheOrAssetLocked(Context app) {
        File cf = cacheFile(app);
        if (PosixFs.isValidRegularFile(cf, AppCompatLogic.MAX_JSON_BYTES)) {
            try {
                byte[] raw = Files.readAllBytes(cf.toPath());
                return AppCompatLogic.parseJson(raw);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = app.getAssets().open(AppCompatLogic.ASSET_PATH)) {
            byte[] raw = PosixFs.readCappedBytes(in, AppCompatLogic.MAX_JSON_BYTES, null,
                "app-recipes.json exceeds " + AppCompatLogic.MAX_JSON_BYTES + " byte limit");
            return AppCompatLogic.parseJson(raw);
        } catch (Throwable ignored) {}
        return AppCompatLogic.defaultRules();
    }

    /**
     * Refreshes {@code <filesDir>/app-recipes.json} from {@code oronix-packages} with ETag & GitHub mirror failover.
     * Validates the JSON strictly before atomically replacing the cache and updating {@link DesktopEntryLogic}.
     * Returns {@code true} if new rules were fetched and applied, or {@code false} on HTTP 304 Not Modified.
     */
    public static boolean refresh(Context ctx, HttpClient.CancelToken cancel) throws IOException {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            File cf = cacheFile(app);
            if (PosixFs.isValidRegularFile(cf, AppCompatLogic.MAX_JSON_BYTES)) {
                try {
                    AppCompatLogic.parseJson(Files.readAllBytes(cf.toPath()));
                    File ef = etagFile(app);
                    if (PosixFs.isValidRegularFile(ef, 4096)) {
                        String raw = new String(Files.readAllBytes(ef.toPath()), StandardCharsets.UTF_8);
                        ifNoneMatch = MirrorLogic.sanitizeHeaderValue(raw);
                    }
                } catch (Throwable ignored) {}
            }
        }

        String rawProxy = PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(
            app, AppCompatLogic.REMOTE_URL, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException("No candidate URL for app-recipes.json");
        }

        IOException lastErr = null;
        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null) cancel.check();
            int connectTimeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            HttpURLConnection conn = null;
            try {
                conn = HttpClient.openFollowingRedirects(
                    app, cand.url, proxy, MirrorLogic.ACCEPT_ANY, ifNoneMatch, null, connectTimeout, cancel);
                if (conn.getResponseCode() == 304) {
                    if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                        GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                    }
                    ensureLoaded(app);
                    return false;
                }
                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                byte[] raw;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    raw = PosixFs.readCappedBytes(in, AppCompatLogic.MAX_JSON_BYTES, cancel,
                        "app-recipes.json exceeds " + AppCompatLogic.MAX_JSON_BYTES + " byte limit");
                }
                AppCompatLogic.Rules parsed = AppCompatLogic.parseJson(raw);
                synchronized (LOCK) {
                    PosixFs.writePrivateBytesAtomic(cacheFile(app), raw, 0600);
                    File ef = etagFile(app);
                    if (!etag.isEmpty()) {
                        PosixFs.writePrivateBytesAtomic(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                    } else {
                        PosixFs.removeIfFileOrSymlink(ef);
                    }
                    DesktopEntryLogic.setActiveRules(parsed);
                    loaded = true;
                }
                AppCatalog.invalidateAll();
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                return true;
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                if (e instanceof HttpClient.CancelledException) throw e;
                lastErr = e;
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
                }
            } finally {
                if (conn != null) {
                    if (cancel != null) cancel.conn.compareAndSet(conn, null);
                    conn.disconnect();
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("Failed to refresh app-recipes.json");
    }

    /**
     * Refreshes compat rules via ETag + mirror + PAT without throwing, reporting whether
     * new rules were applied ({@link RefreshOutcome#UPDATED}), unchanged ({@link RefreshOutcome#NOT_MODIFIED}),
     * or unreachable/failed ({@link RefreshOutcome#FAILED}).
     */
    public static RefreshOutcome refreshWithStatus(Context ctx, HttpClient.CancelToken cancel) {
        if (ctx == null) return RefreshOutcome.FAILED;
        try {
            boolean updated = refresh(ctx, cancel);
            return updated ? RefreshOutcome.UPDATED : RefreshOutcome.NOT_MODIFIED;
        } catch (Throwable ignored) {
            ensureLoaded(ctx);
            return RefreshOutcome.FAILED;
        }
    }

    /** Opportunistically refreshes compat rules without failing the caller on offline/network errors. */
    public static void refreshBestEffort(Context ctx, HttpClient.CancelToken cancel) {
        refreshWithStatus(ctx, cancel);
    }

    public static void refreshBestEffortAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        REFRESH_EXEC.execute(() -> refreshBestEffort(app, null));
    }
}
