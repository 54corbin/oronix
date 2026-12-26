package today.honkai.oronix.distro;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.VerifiedFetch;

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
        byte[] cached = PosixFs.readPrivateBytesNoFollow(cacheFile(app), AppCompatLogic.MAX_JSON_BYTES);
        if (cached != null) {
            try {
                return AppCompatLogic.parseJson(cached);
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
            byte[] cached = PosixFs.readPrivateBytesNoFollow(cacheFile(app), AppCompatLogic.MAX_JSON_BYTES);
            if (cached != null) {
                try {
                    AppCompatLogic.parseJson(cached);
                    String rawEtag = PosixFs.readPrivateTextNoFollow(etagFile(app), 4096);
                    if (rawEtag != null) {
                        ifNoneMatch = MirrorLogic.sanitizeHeaderValue(rawEtag);
                    }
                } catch (Throwable ignored) {}
            }
        }

        final AppCompatLogic.Rules[] parsedHolder = { null };
        VerifiedFetch.FetchResult res = VerifiedFetch.fetchConditionalBytesWithMirrors(
            app,
            AppCompatLogic.REMOTE_URL,
            new VerifiedFetch.MirrorOptions()
                .emptyCandidatesMessage("No candidate URL for app-recipes.json")
                .allFailedMessage("Failed to refresh app-recipes.json"),
            new VerifiedFetch.FetchOptions(AppCompatLogic.MAX_JSON_BYTES)
                .ifNoneMatch(ifNoneMatch.isEmpty() ? null : ifNoneMatch)
                .tooLargeMessage("app-recipes.json exceeds " + AppCompatLogic.MAX_JSON_BYTES + " byte limit")
                .payloadValidator(r -> {
                    if (!r.notModified) {
                        parsedHolder[0] = AppCompatLogic.parseJson(r.bytes);
                    }
                }),
            cancel);
        if (res.notModified) {
            ensureLoaded(app);
            return false;
        }
        synchronized (LOCK) {
            PosixFs.writePrivateBytesAtomic(cacheFile(app), res.bytes, 0600);
            File ef = etagFile(app);
            if (!res.etag.isEmpty()) {
                PosixFs.writePrivateBytesAtomic(ef, (res.etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
            } else {
                PosixFs.removeIfFileOrSymlink(ef);
            }
            DesktopEntryLogic.setActiveRules(parsedHolder[0]);
            loaded = true;
        }
        AppCatalog.invalidateAll();
        return true;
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
