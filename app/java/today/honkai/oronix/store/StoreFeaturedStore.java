package today.honkai.oronix.store;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.ui.AsyncActionRunner;

/**
 * Curated Store catalog cache (<filesDir>/store-featured.json) seeded from APK assets and refreshed
 * silently in the background via ETag + GitHub mirror failover.
 */
final class StoreFeaturedStore {
    private static final Object LOCK = new Object();
    private static final String CATALOG_ASSET = "store-featured.json";
    private static final String CATALOG_FILE = "store-featured.json";
    private static final String ETAG_FILE = "store-featured.etag";
    private static final long REFRESH_THROTTLE_MS = 30L * 60L * 1000L;

    private static final AtomicBoolean REFRESHING = new AtomicBoolean(false);
    private static final AtomicLong LAST_ATTEMPT_MS = new AtomicLong(0L);

    private StoreFeaturedStore() {}

    static final class RefreshResult {
        final boolean notModified;
        final StoreFeaturedLogic.Catalog catalog;

        RefreshResult(boolean notModified, StoreFeaturedLogic.Catalog catalog) {
            this.notModified = notModified;
            this.catalog = catalog;
        }
    }

    private static File catalogFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CATALOG_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    static StoreFeaturedLogic.Catalog load(Context ctx) {
        String cachedJson = readCachedCatalogJson(ctx);
        if (cachedJson != null) {
            try {
                return StoreFeaturedLogic.parseCatalogJson(cachedJson);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = ctx.getApplicationContext().getAssets().open(CATALOG_ASSET)) {
            String bundled = PosixFs.readCappedUtf8(in, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES, null,
                "Featured catalog exceeds " + (StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES / 1048576) + " MB limit");
            return StoreFeaturedLogic.parseCatalogJson(bundled);
        } catch (Throwable ignored) {
            return StoreFeaturedLogic.Catalog.EMPTY;
        }
    }

    private static String readCachedCatalogJson(Context ctx) {
        synchronized (LOCK) {
            File f = catalogFile(ctx);
            if (!PosixFs.isValidRegularFile(f, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES)) return null;
            try {
                return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * Triggers a silent, throttled, non-blocking background ETag refresh of store-featured.json.
     * Invokes {@code onUpdated} (on the background thread) only when a newer catalog is downloaded.
     */
    static void refreshIfStaleAsync(Context ctx, String effectiveProxy,
                                    Consumer<StoreFeaturedLogic.Catalog> onUpdated) {
        Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        long lastCheck = Math.max(LAST_ATTEMPT_MS.get(), StorePrefs.getFeaturedLastCheckMs(app));
        if (lastCheck > 0L && now >= lastCheck && (now - lastCheck) < REFRESH_THROTTLE_MS) {
            return;
        }
        if (!REFRESHING.compareAndSet(false, true)) return;
        LAST_ATTEMPT_MS.set(now);
        AsyncActionRunner.runBackground(() -> {
            try {
                RefreshResult res = refreshCatalog(app, effectiveProxy, null);
                StorePrefs.setFeaturedLastCheckMs(app, System.currentTimeMillis());
                if (!res.notModified && res.catalog != null && !res.catalog.isEmpty() && onUpdated != null) {
                    onUpdated.accept(res.catalog);
                }
            } catch (Throwable ignored) {
                /* Silent background refresh: never interrupt or nag the user when offline. */
            } finally {
                REFRESHING.set(false);
            }
        });
    }

    static RefreshResult refreshCatalog(Context ctx, String effectiveProxy,
                                        HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedCatalogJson(app);
            if (cached != null) {
                try {
                    StoreFeaturedLogic.parseCatalogJson(cached);
                    File ef = etagFile(app);
                    if (PosixFs.isValidRegularFile(ef, 4096)) {
                        String raw = new String(Files.readAllBytes(ef.toPath()), StandardCharsets.UTF_8);
                        ifNoneMatch = MirrorLogic.sanitizeHeaderValue(raw);
                    }
                } catch (Throwable ignored) {}
            }
        }

        String rawProxy = (effectiveProxy != null && !effectiveProxy.trim().isEmpty())
            ? effectiveProxy.trim() : PrefsStore.getProxy(app);
        Proxy proxy = HttpClient.parseProxy(rawProxy);
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(
            app, StoreFeaturedLogic.CATALOG_URL, rawProxy);
        if (candidates.isEmpty()) {
            throw new IOException("No candidate URL for featured catalog");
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
                    return new RefreshResult(true, load(app));
                }

                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                String json;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    json = PosixFs.readCappedUtf8(in, StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES, cancel,
                        "Featured catalog exceeds " + (StoreFeaturedLogic.MAX_CATALOG_JSON_BYTES / 1048576) + " MB limit");
                }
                if (json.trim().isEmpty()) {
                    throw new IOException("Empty featured catalog response");
                }
                StoreFeaturedLogic.Catalog parsed = StoreFeaturedLogic.parseCatalogJson(json);
                synchronized (LOCK) {
                    PosixFs.writePrivateBytesAtomic(catalogFile(app), json.getBytes(StandardCharsets.UTF_8), 0600);
                    File ef = etagFile(app);
                    if (!etag.isEmpty()) {
                        PosixFs.writePrivateBytesAtomic(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                    } else {
                        PosixFs.removeIfFileOrSymlink(ef);
                    }
                }
                if (cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
                    GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
                }
                return new RefreshResult(false, parsed);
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
        throw lastErr != null ? lastErr : new IOException("Failed to refresh featured catalog");
    }
}
