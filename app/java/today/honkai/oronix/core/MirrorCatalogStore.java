package today.honkai.oronix.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.I18n;

/**
 * Android storage, coalesced background loader, and Tier-1 silent ETag + ECDSA P-256 refresher
 * for the official {@code Era-Nova/oronix-mirrors} Catalog v1.
 */
public final class MirrorCatalogStore {
    private static final String TAG = "OronixMirrors";
    private static final String SEED_ASSET_PATH = "mirrors/mirrors-seed.json";
    private static final String MIRRORS_DIR = "mirrors";
    private static final String INDEX_FILE = "official-index.json";
    private static final String SIG_FILE = "official-index.sig";
    private static final String ETAG_FILE = "official-index.etag";

    private static final Object CATALOG_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean WARM_RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean WARM_DIRTY = new AtomicBoolean(false);

    private static volatile MirrorCatalogLogic.MirrorCatalog cachedSeed;
    private static volatile MirrorCatalogLogic.MirrorCatalog cachedOfficial;
    private static volatile MirrorCatalogLogic.MirrorCatalog cachedActive;

    private MirrorCatalogStore() {}

    public enum RefreshStatus { UPDATED, NOT_MODIFIED, UNCONFIGURED_KEYS, FAILED }

    public static final class RefreshResult {
        public final RefreshStatus status;
        public final MirrorCatalogLogic.MirrorCatalog catalog;
        public final String error;

        public RefreshResult(RefreshStatus status, MirrorCatalogLogic.MirrorCatalog catalog, String error) {
            this.status = status != null ? status : RefreshStatus.FAILED;
            this.catalog = catalog != null ? catalog : MirrorCatalogLogic.MINIMAL_FALLBACK;
            this.error = error != null ? error : "";
        }
    }

    public static void addListener(Runnable listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Runnable listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            MAIN.post(() -> { try { r.run(); } catch (Throwable ignored) {} });
        }
    }

    public static boolean isLoaded() {
        return cachedActive != null;
    }

    /** Non-blocking coalesced background loader (safe from Application.onCreate or UI thread). */
    public static void warmAsync(Context ctx) {
        if (ctx == null) return;
        MirrorCatalogLogic.markAndroidRuntime();
        WARM_DIRTY.set(true);
        if (!WARM_RUNNING.compareAndSet(false, true)) return;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    while (WARM_DIRTY.getAndSet(false)) {
                        try {
                            loadInternal(app);
                            notifyListeners();
                        } catch (Throwable ignored) {}
                    }
                    WARM_RUNNING.set(false);
                    if (!WARM_DIRTY.get() || !WARM_RUNNING.compareAndSet(false, true)) return;
                }
            } catch (Throwable ignored) {
                WARM_RUNNING.set(false);
            }
        }, "OronixMirrorCatalogWarm");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Returns warm catalog immediately; on background threads loads synchronously if cold;
     * on the UI thread triggers {@link #warmAsync(Context)} and returns fallback with zero disk I/O.
     */
    public static MirrorCatalogLogic.MirrorCatalog activeCatalog(Context ctx) {
        MirrorCatalogLogic.MirrorCatalog cur = cachedActive;
        if (cur != null) return cur;
        if (ctx == null) return MirrorCatalogLogic.activeCatalog();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            warmAsync(ctx);
            return MirrorCatalogLogic.MINIMAL_FALLBACK;
        }
        return get(ctx);
    }

    public static MirrorCatalogLogic.MirrorCatalog get(Context ctx) {
        MirrorCatalogLogic.MirrorCatalog cur = cachedActive;
        if (cur != null) return cur;
        return ctx == null ? MirrorCatalogLogic.activeCatalog() : loadInternal(ctx.getApplicationContext());
    }

    private static MirrorCatalogLogic.MirrorCatalog loadInternal(Context app) {
        MirrorCatalogLogic.markAndroidRuntime();
        synchronized (CATALOG_LOCK) {
            MirrorCatalogLogic.MirrorCatalog seed = loadSeedLocked(app);
            MirrorCatalogLogic.MirrorCatalog disk = loadVerifiedDiskLocked(app, seed);
            MirrorCatalogLogic.MirrorCatalog active = disk != null ? disk : seed;
            cachedOfficial = disk;
            cachedActive = active;
            MirrorCatalogLogic.setActiveCatalog(active);
            return active;
        }
    }

    private static MirrorCatalogLogic.MirrorCatalog loadSeedLocked(Context app) {
        MirrorCatalogLogic.MirrorCatalog seed = cachedSeed;
        if (seed != null) return seed;
        try {
            byte[] raw = PosixFs.readAssetBytes(app, SEED_ASSET_PATH);
            if (raw != null && raw.length > 0 && raw.length <= MirrorCatalogLogic.MAX_CATALOG_BYTES) {
                cachedSeed = MirrorCatalogLogic.parseOfficialCatalog(raw);
                return cachedSeed;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to parse bundled " + SEED_ASSET_PATH, t);
        }
        cachedSeed = MirrorCatalogLogic.MINIMAL_FALLBACK;
        return cachedSeed;
    }

    private static MirrorCatalogLogic.MirrorCatalog loadVerifiedDiskLocked(
            Context app, MirrorCatalogLogic.MirrorCatalog seed) {
        if (MirrorCatalogLogic.PINNED_CATALOG_PUBKEYS_SPKI_B64.isEmpty()) return null;
        File dir = mirrorsDir(app);
        byte[] jsonBytes = PosixFs.readPrivateBytesNoFollow(new File(dir, INDEX_FILE), MirrorCatalogLogic.MAX_CATALOG_BYTES);
        String sigText = PosixFs.readPrivateTextNoFollow(new File(dir, SIG_FILE), MirrorCatalogLogic.MAX_SIG_BYTES);
        if (jsonBytes == null || sigText == null) return null;
        if (!MirrorCatalogLogic.verifyOfficialSignature(jsonBytes, sigText)) {
            String warn = "SECURITY: Cached mirrors catalog signature failed; falling back to bundled seed";
            Log.w(TAG, warn);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "mirrors", warn);
            return null;
        }
        try {
            MirrorCatalogLogic.MirrorCatalog parsed = MirrorCatalogLogic.parseOfficialCatalog(jsonBytes);
            long seedSeq = seed != null ? seed.catalogSeq : 0L;
            return MirrorCatalogLogic.isCatalogSeqAllowed(parsed.catalogSeq, 0L, seedSeq) ? parsed : null;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to parse cached official mirrors catalog", t);
            return null;
        }
    }

    public static boolean isUsingVerifiedOnline(Context ctx) {
        if (ctx != null && cachedActive == null && Looper.myLooper() != Looper.getMainLooper()) get(ctx);
        return cachedOfficial != null;
    }

    public static long activeCatalogSeq(Context ctx) {
        return activeCatalog(ctx).catalogSeq;
    }

    public static long lastUpdatedAtMs(Context ctx) {
        if (ctx == null || !isUsingVerifiedOnline(ctx)) return 0L;
        File f = new File(mirrorsDir(ctx.getApplicationContext()), INDEX_FILE);
        return (f.isFile() && !PosixFs.isSymlink(f)) ? f.lastModified() : 0L;
    }

    /** Active healthy GitHub proxy prefixes, falling back to ALL official prefixes if all are marked unhealthy. */
    public static List<String> activeHealthyGithubMirrors(Context ctx) {
        return activeCatalog(ctx).activeHealthyGithubMirrorPrefixes();
    }

    public static MirrorCatalogLogic.ProfileSpec defaultProfile(Context ctx) {
        return MirrorCatalogLogic.resolveDefaultProfile(activeCatalog(ctx), I18n.effectiveTag());
    }

    public static String defaultMirrorId(Context ctx) {
        MirrorCatalogLogic.ProfileSpec prof = defaultProfile(ctx);
        return (prof != null && !prof.defaultMirrorId.isEmpty()) ? prof.defaultMirrorId : MirrorLogic.ID_OFFICIAL;
    }

    public static String defaultGithubMirrorMode(Context ctx) {
        MirrorCatalogLogic.ProfileSpec prof = defaultProfile(ctx);
        return (prof != null && !prof.githubMirrorMode.isEmpty()) ? prof.githubMirrorMode : GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
    }

    public static void applyProfile(Context ctx, MirrorCatalogLogic.ProfileSpec profile) {
        if (ctx == null || profile == null) return;
        Context app = ctx.getApplicationContext();
        PrefsStore.setMirror(app, profile.defaultMirrorId);
        PrefsStore.setGithubMirrorConfig(app, profile.githubMirrorMode, "");
        if (!profile.extraCacheIds.isEmpty()) {
            Set<String> want = new HashSet<>(profile.extraCacheIds);
            List<MirrorLogic.ExtraCacheSpec> caches = PrefsStore.getExtraCaches(app);
            boolean changed = false;
            for (int i = 0; i < caches.size(); i++) {
                MirrorLogic.ExtraCacheSpec c = caches.get(i);
                if (c != null && c.builtin && want.contains(c.id) && !c.enabled) {
                    caches.set(i, new MirrorLogic.ExtraCacheSpec(
                        c.id, c.name, c.url, c.publicKey, c.priority, true, true));
                    changed = true;
                }
            }
            if (changed) PrefsStore.saveExtraCaches(app, caches);
        }
    }

    public static RefreshResult refreshOfficialCatalog(Context ctx, HttpClient.CancelToken cancel) {
        if (ctx == null) {
            return new RefreshResult(RefreshStatus.FAILED, MirrorCatalogLogic.MINIMAL_FALLBACK, "Context is null");
        }
        Context app = ctx.getApplicationContext();
        MirrorCatalogLogic.MirrorCatalog current = get(app);
        if (MirrorCatalogLogic.PINNED_CATALOG_PUBKEYS_SPKI_B64.isEmpty()) {
            return new RefreshResult(RefreshStatus.UNCONFIGURED_KEYS, current, "");
        }
        if (cancel != null && cancel.isCancelled()) {
            return new RefreshResult(RefreshStatus.FAILED, current, "Cancelled");
        }

        File dir = mirrorsDir(app);
        File jsonFile = new File(dir, INDEX_FILE);
        File sigFile = new File(dir, SIG_FILE);
        File etagFile = new File(dir, ETAG_FILE);
        final String savedEtag;
        synchronized (CATALOG_LOCK) {
            String rawEtag = cachedOfficial != null ? PosixFs.readPrivateTextNoFollow(etagFile, 4096) : null;
            savedEtag = rawEtag != null ? MirrorLogic.sanitizeHeaderValue(rawEtag.trim()) : "";
        }

        try {
            return VerifiedFetch.runWithMirrors(
                app,
                MirrorCatalogLogic.OFFICIAL_CATALOG_URL,
                new VerifiedFetch.MirrorOptions()
                    .requireHttpsCandidate(true)
                    .candidateFilter(cand ->
                        MirrorLogic.validateHttpRedirect(MirrorCatalogLogic.OFFICIAL_CATALOG_URL,
                            MirrorCatalogLogic.OFFICIAL_CATALOG_URL, cand.url) == null
                        && MirrorLogic.validateHttpRedirect(MirrorCatalogLogic.OFFICIAL_CATALOG_SIG_URL,
                            MirrorCatalogLogic.OFFICIAL_CATALOG_SIG_URL, deriveSigUrl(cand.url)) == null)
                    .emptyCandidatesMessage("No candidate URL")
                    .allFailedMessage("Failed to fetch mirrors catalog"),
                cancel,
                (cand, proxy, timeout) -> {
                    boolean pubDns = cand.isMirrored() && proxy == null;
                    VerifiedFetch.FetchResult idxRes = VerifiedFetch.fetchConditionalBytes(
                        app, cand.url, proxy,
                        new VerifiedFetch.FetchOptions(MirrorCatalogLogic.MAX_CATALOG_BYTES)
                            .accept("application/json, */*;q=0.8")
                            .ifNoneMatch(savedEtag.isEmpty() ? null : savedEtag)
                            .connectTimeoutMs(timeout).retryTransient5xx(true).requirePublicDns(pubDns),
                        cancel);

                    if (idxRes.notModified && cachedOfficial != null) {
                        synchronized (CATALOG_LOCK) {
                            MirrorCatalogLogic.MirrorCatalog verified = loadVerifiedDiskLocked(app, loadSeedLocked(app));
                            if (verified != null) {
                                cachedOfficial = verified;
                                cachedActive = verified;
                                MirrorCatalogLogic.setActiveCatalog(verified);
                                writeEtagBestEffort(etagFile, idxRes.etag);
                                return new RefreshResult(RefreshStatus.NOT_MODIFIED, verified, "");
                            }
                            PosixFs.removeIfFileOrSymlink(etagFile);
                        }
                        idxRes = VerifiedFetch.fetchConditionalBytes(
                            app, cand.url, proxy,
                            new VerifiedFetch.FetchOptions(MirrorCatalogLogic.MAX_CATALOG_BYTES)
                                .accept("application/json, */*;q=0.8")
                                .connectTimeoutMs(timeout).retryTransient5xx(true).requirePublicDns(pubDns),
                            cancel);
                    }

                    VerifiedFetch.FetchResult sigRes = VerifiedFetch.fetchConditionalBytes(
                        app, deriveSigUrl(cand.url), proxy,
                        new VerifiedFetch.FetchOptions(MirrorCatalogLogic.MAX_SIG_BYTES)
                            .accept("text/plain, */*;q=0.8")
                            .connectTimeoutMs(timeout).retryTransient5xx(true)
                            .identityEncoding(true).requirePublicDns(pubDns),
                        cancel);
                    String sigRaw = sigRes.utf8();

                    if (!MirrorCatalogLogic.verifyOfficialSignature(idxRes.bytes, sigRaw)) {
                        String warn = "SECURITY: Mirrors catalog ECDSA signature failed from " + cand.url;
                        Log.w(TAG, warn);
                        AppLogStore.append("", AppLogStore.CAT_EVENT, "mirrors", warn);
                        throw new IOException("Mirrors catalog signature verification failed");
                    }

                    MirrorCatalogLogic.MirrorCatalog parsed;
                    try {
                        parsed = MirrorCatalogLogic.parseOfficialCatalog(idxRes.bytes);
                    } catch (IllegalArgumentException iae) {
                        throw new IOException("Invalid mirrors catalog JSON: " + iae.getMessage(), iae);
                    }

                    synchronized (CATALOG_LOCK) {
                        MirrorCatalogLogic.MirrorCatalog seed = loadSeedLocked(app);
                        long curSeq = cachedOfficial != null ? cachedOfficial.catalogSeq : 0L;
                        if (!MirrorCatalogLogic.isCatalogSeqAllowed(parsed.catalogSeq, curSeq, seed.catalogSeq)) {
                            throw new IOException("Stale mirrors catalog catalogSeq=" + parsed.catalogSeq);
                        }
                        if (!PosixFs.ensurePrivateDirNoFollow(dir, 0700)) {
                            throw new IOException("Unable to prepare mirrors cache directory");
                        }
                        PosixFs.writePrivateBytesAtomic(sigFile, (sigRaw.trim() + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                        PosixFs.writePrivateBytesAtomic(jsonFile, idxRes.bytes, 0600);
                        if (!idxRes.etag.isEmpty()) writeEtagBestEffort(etagFile, idxRes.etag);
                        else PosixFs.removeIfFileOrSymlink(etagFile);
                        cachedOfficial = parsed;
                        cachedActive = parsed;
                        MirrorCatalogLogic.setActiveCatalog(parsed);
                    }
                    notifyListeners();
                    return new RefreshResult(RefreshStatus.UPDATED, parsed, "");
                });
        } catch (Throwable t) {
            String msg = t.getMessage();
            return new RefreshResult(RefreshStatus.FAILED, get(app),
                (msg != null && !msg.trim().isEmpty()) ? msg.trim() : t.getClass().getSimpleName());
        }
    }

    private static void writeEtagBestEffort(File etagFile, String etag) {
        if (etag == null || etag.isEmpty()) return;
        try {
            PosixFs.writePrivateBytesAtomic(etagFile, (etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
        } catch (Throwable ignored) {}
    }

    private static File mirrorsDir(Context app) {
        return new File(app.getFilesDir(), MIRRORS_DIR);
    }

    private static String deriveSigUrl(String indexCandidateUrl) {
        return (indexCandidateUrl != null && indexCandidateUrl.endsWith("/index.json"))
            ? (indexCandidateUrl + ".sig") : MirrorCatalogLogic.OFFICIAL_CATALOG_SIG_URL;
    }
}
