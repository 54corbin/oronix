package today.honkai.oronix.gpu;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Signed GPU Catalog v2 repository (ECDSA P-256 verified disk cache + bundled rules seed +
 * official-URL streaming SHA-256 pack downloader).
 */
public final class TurnipRepo {
    private static final String TAG = "OronixGPU";
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final int MAX_SIG_BYTES = 4096;

    /* Catalog v2 persistent signed cache under <filesDir> */
    private static final String CATALOG_V2_FILE = "gpu-catalog-v2.json";
    private static final String CATALOG_V2_SIG_FILE = "gpu-catalog-v2.sig";
    private static final String CATALOG_V2_ETAG_FILE = "gpu-catalog-v2.etag";
    private static final String SEED_ASSET_PATH = "gpu/rules-seed.json";
    private static final Object CATALOG_V2_LOCK = new Object();

    private static volatile GpuCatalogLogic.CatalogV2 cachedSeedV2;
    private static volatile GpuCatalogLogic.CatalogV2 cachedVerifiedV2;
    private static volatile long cachedV2JsonMtime = -1L;
    private static volatile long cachedV2JsonLen = -1L;
    private static volatile long cachedV2SigMtime = -1L;
    private static volatile long cachedV2SigLen = -1L;

    private TurnipRepo() {}

    /** Progress callback for Catalog v2 metadata fetches and official release pack downloads. */
    public interface ProgressCallback {
        void onProgress(long done, long total);
        default void onStage(String stage) {}
    }

    /* ======================== 1. SIGNED CATALOG V2 REPOSITORY ======================== */

    /** Reads and parses the offline bundled {@code assets/gpu/rules-seed.json} (memoized). */
    public static GpuCatalogLogic.CatalogV2 readSeedCatalogV2(Context ctx) {
        GpuCatalogLogic.CatalogV2 memo = cachedSeedV2;
        if (memo != null) return memo;
        if (ctx == null) return null;
        try {
            byte[] raw = PosixFs.readAssetBytes(ctx.getApplicationContext(), SEED_ASSET_PATH);
            if (raw == null || raw.length == 0 || raw.length > GpuCatalogLogic.MAX_CATALOG_BYTES) {
                return null;
            }
            GpuCatalogLogic.CatalogV2 parsed =
                GpuCatalogLogic.parseCatalog(new String(raw, StandardCharsets.UTF_8));
            cachedSeedV2 = parsed;
            return parsed;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to parse bundled " + SEED_ASSET_PATH, t);
            return null;
        }
    }

    private static GpuCatalogLogic.CatalogV2 readVerifiedDiskCatalogV2(Context ctx) {
        return readVerifiedDiskCatalogV2(ctx, false);
    }

    private static GpuCatalogLogic.CatalogV2 readVerifiedDiskCatalogV2(Context ctx, boolean forceReverify) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        File filesDir = app.getFilesDir();
        File jsonFile = new File(filesDir, CATALOG_V2_FILE);
        File sigFile = new File(filesDir, CATALOG_V2_SIG_FILE);
        synchronized (CATALOG_V2_LOCK) {
            if (!jsonFile.isFile() || PosixFs.isSymlink(jsonFile)
                    || !sigFile.isFile() || PosixFs.isSymlink(sigFile)) {
                clearCatalogV2MemoLocked();
                return null;
            }
            long jsonLen = jsonFile.length();
            long sigLen = sigFile.length();
            if (jsonLen <= 0L || jsonLen > GpuCatalogLogic.MAX_CATALOG_BYTES
                    || sigLen <= 0L || sigLen > MAX_SIG_BYTES) {
                clearCatalogV2MemoLocked();
                return null;
            }
            long jsonMtime = jsonFile.lastModified();
            long sigMtime = sigFile.lastModified();
            GpuCatalogLogic.CatalogV2 memo = cachedVerifiedV2;
            if (!forceReverify && memo != null && jsonMtime == cachedV2JsonMtime && jsonLen == cachedV2JsonLen
                    && sigMtime == cachedV2SigMtime && sigLen == cachedV2SigLen) {
                return memo;
            }
            try {
                byte[] jsonBytes = Files.readAllBytes(jsonFile.toPath());
                String sigText = new String(Files.readAllBytes(sigFile.toPath()), StandardCharsets.UTF_8);
                if (!GpuCatalogLogic.verifyCatalogSignature(jsonBytes, sigText)) {
                    String warn = "SECURITY: Cached GPU Catalog v2 signature verification failed; falling back to bundled rules seed";
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    clearCatalogV2MemoLocked();
                    return null;
                }
                GpuCatalogLogic.CatalogV2 parsed =
                    GpuCatalogLogic.parseCatalog(new String(jsonBytes, StandardCharsets.UTF_8));
                if (parsed.isRulesSeedOnly() || parsed.catalogSeq <= 0L) {
                    clearCatalogV2MemoLocked();
                    return null;
                }
                cachedVerifiedV2 = parsed;
                cachedV2JsonMtime = jsonMtime;
                cachedV2JsonLen = jsonLen;
                cachedV2SigMtime = sigMtime;
                cachedV2SigLen = sigLen;
                return parsed;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to read verified cached GPU Catalog v2", t);
                clearCatalogV2MemoLocked();
                return null;
            }
        }
    }

    private static void clearCatalogV2MemoLocked() {
        cachedVerifiedV2 = null;
        cachedV2JsonMtime = -1L;
        cachedV2JsonLen = -1L;
        cachedV2SigMtime = -1L;
        cachedV2SigLen = -1L;
    }

    /** Returns true if a verified online Catalog v2 is already warm in memory. */
    public static boolean isVerifiedCatalogMemoWarm() {
        return cachedVerifiedV2 != null;
    }

    /**
     * Returns the already-verified in-memory Catalog v2 (or memoized offline rules seed) without
     * blocking on disk ECDSA verification. Suitable for main UI thread rendering.
     */
    public static GpuCatalogLogic.CatalogV2 peekCachedCatalogV2(Context ctx) {
        GpuCatalogLogic.CatalogV2 memo = cachedVerifiedV2;
        if (memo != null) return memo;
        GpuCatalogLogic.CatalogV2 seed = cachedSeedV2;
        if (seed != null) return seed;
        return ctx != null ? readSeedCatalogV2(ctx) : null;
    }

    /**
     * Returns the verified on-disk Catalog v2 (re-verifying its ECDSA P-256 signature against
     * the cached {@code .sig} whenever files change), transparently falling back to
     * {@link #readSeedCatalogV2(Context)} if missing or corrupt.
     */
    public static GpuCatalogLogic.CatalogV2 readCachedCatalogV2(Context ctx) {
        if (ctx == null) return null;
        GpuCatalogLogic.CatalogV2 verified = readVerifiedDiskCatalogV2(ctx);
        return verified != null ? verified : readSeedCatalogV2(ctx);
    }

    /** Returns true when a signature-verified full online Catalog v2 is cached on disk. */
    public static boolean hasVerifiedCachedCatalogV2(Context ctx) {
        GpuCatalogLogic.CatalogV2 verified = readVerifiedDiskCatalogV2(ctx);
        return verified != null && !verified.isRulesSeedOnly();
    }

    /** Returns the mtime (ms) of the verified on-disk Catalog v2, or {@code 0} if absent. */
    public static long cachedCatalogV2MtimeMs(Context ctx) {
        if (ctx == null || readVerifiedDiskCatalogV2(ctx) == null) return 0L;
        File jsonFile = new File(ctx.getApplicationContext().getFilesDir(), CATALOG_V2_FILE);
        return jsonFile.isFile() ? jsonFile.lastModified() : 0L;
    }

    /** Returns true when a verified on-disk Catalog v2 exists and is within the freshness TTL. */
    public static boolean isCachedCatalogV2Fresh(Context ctx) {
        long mtime = cachedCatalogV2MtimeMs(ctx);
        return mtime > 0L && (System.currentTimeMillis() - mtime) < CACHE_TTL_MS;
    }

    /**
     * Fetches {@code catalog/v2/index.json} and {@code catalog/v2/index.json.sig} over Oronix's
     * mirror/direct failover chain with ETag support, strictly verifying the ECDSA P-256 signature
     * BEFORE parsing or atomically persisting to {@code <filesDir>/gpu-catalog-v2.{json,sig}}.
     */
    public static GpuCatalogLogic.CatalogV2 fetchCatalogV2(Context ctx,
                                                           boolean force,
                                                           HttpClient.CancelToken cancelTok,
                                                           ProgressCallback progress) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_fetch_failed));
        if (cancelTok != null) cancelTok.check();

        Context a = ctx.getApplicationContext();
        File filesDir = a.getFilesDir();
        File jsonFile = new File(filesDir, CATALOG_V2_FILE);
        File sigFile = new File(filesDir, CATALOG_V2_SIG_FILE);
        File etagFile = new File(filesDir, CATALOG_V2_ETAG_FILE);

        GpuCatalogLogic.CatalogV2 cached = readVerifiedDiskCatalogV2(a);
        if (!force && cached != null && !cached.isRulesSeedOnly()
                && (System.currentTimeMillis() - jsonFile.lastModified()) < CACHE_TTL_MS) {
            return cached;
        }

        final String savedEtag = (cached != null) ? PosixFs.readTrimmed(etagFile) : "";
        final HttpClient.DlProgress idxProgress = progress != null ? progress::onProgress : null;

        return VerifiedFetch.runWithMirrors(
            a,
            GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL,
            new VerifiedFetch.MirrorOptions()
                .bypassCooldown(force)
                .candidateFilter(cand ->
                    MirrorLogic.validateHttpRedirect(
                        GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL,
                        GpuCatalogLogic.OFFICIAL_CATALOG_INDEX_URL,
                        cand.url) == null
                    && MirrorLogic.validateHttpRedirect(
                        GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL,
                        GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL,
                        deriveCandidateSigUrl(cand.url)) == null)
                .onCandidateStart(cand -> {
                    if (progress != null) {
                        progress.onStage(I18n.t(cand.isMirrored()
                            ? S.turnip_stage_connect_mirror : S.turnip_stage_connect_gh));
                    }
                })
                .emptyCandidatesMessage(I18n.t(S.turnip_fetch_failed))
                .allFailedMessage(I18n.t(S.turnip_fetch_failed)),
            cancelTok,
            (cand, proxy, timeout) -> {
                VerifiedFetch.FetchResult idxRes = VerifiedFetch.fetchConditionalBytes(
                    a, cand.url, proxy,
                    new VerifiedFetch.FetchOptions(GpuCatalogLogic.MAX_CATALOG_BYTES)
                        .accept("application/json, */*;q=0.8")
                        .ifNoneMatch(savedEtag.isEmpty() ? null : savedEtag)
                        .connectTimeoutMs(timeout)
                        .retryTransient5xx(true)
                        .progress(idxProgress),
                    cancelTok);
                if (idxRes.notModified && cached != null) {
                    /* Force full disk ECDSA re-verification before honoring 304 so a corrupt cache is never kept. */
                    GpuCatalogLogic.CatalogV2 rechecked = readVerifiedDiskCatalogV2(a, true);
                    if (rechecked != null) {
                        synchronized (CATALOG_V2_LOCK) {
                            long now = System.currentTimeMillis();
                            if (jsonFile.setLastModified(now)) {
                                cachedV2JsonMtime = jsonFile.lastModified();
                            }
                            if (!idxRes.etag.isEmpty()) {
                                try {
                                    PosixFs.writePrivateBytesAtomic(etagFile,
                                        (idxRes.etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                                } catch (Throwable ignored) {}
                            }
                        }
                        return rechecked;
                    }
                    /* Disk cache became invalid concurrently: drop stale ETag and re-fetch unconditionally. */
                    synchronized (CATALOG_V2_LOCK) {
                        etagFile.delete();
                    }
                    idxRes = VerifiedFetch.fetchConditionalBytes(
                        a, cand.url, proxy,
                        new VerifiedFetch.FetchOptions(GpuCatalogLogic.MAX_CATALOG_BYTES)
                            .accept("application/json, */*;q=0.8")
                            .connectTimeoutMs(timeout)
                            .retryTransient5xx(true)
                            .progress(idxProgress),
                        cancelTok);
                }

                /* Explicitly request identity encoding for the tiny 97-byte .sig to bypass GitHub
                 * Fastly/Varnish gzip cache-miss 503 (Backend.max_conn reached) bursts. */
                String sigUrl = deriveCandidateSigUrl(cand.url);
                VerifiedFetch.FetchResult sigRes = VerifiedFetch.fetchConditionalBytes(
                    a, sigUrl, proxy,
                    new VerifiedFetch.FetchOptions(MAX_SIG_BYTES)
                        .accept("text/plain, */*;q=0.8")
                        .connectTimeoutMs(timeout)
                        .retryTransient5xx(true)
                        .identityEncoding(true),
                    cancelTok);
                String sigRaw = sigRes.utf8();

                /* CRITICAL SECURITY GATE: verify ECDSA P-256 signature BEFORE parsing or writing disk. */
                if (!GpuCatalogLogic.verifyCatalogSignature(idxRes.bytes, sigRaw)) {
                    String warn = "SECURITY: GPU Catalog v2 ECDSA signature verification failed from " + cand.url;
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    throw new IOException(I18n.t(S.turnip_catalog_v2_sig_failed));
                }
                String sigText = sigRaw.trim();

                GpuCatalogLogic.CatalogV2 parsed;
                try {
                    parsed = GpuCatalogLogic.parseCatalog(idxRes.utf8());
                } catch (IllegalArgumentException iae) {
                    throw new IOException("Invalid GPU Catalog v2 JSON: " + iae.getMessage(), iae);
                }

                if (parsed.isRulesSeedOnly()) {
                    throw new IOException("Invalid GPU Catalog v2 JSON: rules-seed-only document rejected");
                }

                /* Anti-rollback guard: reject non-positive catalogSeq or any downgrade below verified cache / seed floor. */
                long minAllowedSeq = 0L;
                if (cached != null && cached.catalogSeq > minAllowedSeq) {
                    minAllowedSeq = cached.catalogSeq;
                }
                GpuCatalogLogic.CatalogV2 seedFloor = readSeedCatalogV2(a);
                if (seedFloor != null && seedFloor.catalogSeq > minAllowedSeq) {
                    minAllowedSeq = seedFloor.catalogSeq;
                }
                if (parsed.catalogSeq <= 0L || (minAllowedSeq > 0L && parsed.catalogSeq < minAllowedSeq)) {
                    String warn = "GPU Catalog v2 mirror served stale/invalid catalogSeq=" + parsed.catalogSeq
                        + " (min allowed " + Math.max(1L, minAllowedSeq) + ") from " + cand.url;
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                    throw new IOException("Stale GPU Catalog v2 sequence from mirror");
                }

                synchronized (CATALOG_V2_LOCK) {
                    try {
                        PosixFs.writePrivateBytesAtomic(sigFile, (sigText + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                        PosixFs.writePrivateBytesAtomic(jsonFile, idxRes.bytes, 0600);
                    } catch (IOException writeErr) {
                        clearCatalogV2MemoLocked();
                        etagFile.delete();
                        throw writeErr;
                    }
                    if (!idxRes.etag.isEmpty()) {
                        try {
                            PosixFs.writePrivateBytesAtomic(etagFile,
                                (idxRes.etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                        } catch (Throwable ignored) {}
                    } else {
                        etagFile.delete();
                    }
                    cachedVerifiedV2 = parsed;
                    cachedV2JsonMtime = jsonFile.lastModified();
                    cachedV2JsonLen = jsonFile.length();
                    cachedV2SigMtime = sigFile.lastModified();
                    cachedV2SigLen = sigFile.length();
                }
                return parsed;
            });
    }

    /**
     * Downloads an official {@code Era-Nova/oronix-gpu} release pack ZIP into app cache, strictly
     * enforcing {@link GpuCatalogLogic#isOfficialGpuReleaseUrl(String)}, redirect validation,
     * per-hop GitHub token policy, {@link GpuCatalogLogic#MAX_PACK_BYTES} (128 MiB) cap, and
     * single-pass streaming SHA-256 verification.
     */
    public static File downloadVerifiedPack(Context ctx,
                                            String url,
                                            String expectedSha256,
                                            long expectedSize,
                                            String displayName,
                                            Proxy proxy,
                                            HttpClient.CancelToken cancelTok,
                                            ProgressCallback progress) throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        if (cancelTok != null) cancelTok.check();

        if (!GpuCatalogLogic.isOfficialGpuReleaseUrl(url)) {
            String warn = "SECURITY: Refusing GPU pack download from non-official URL: "
                + (url != null ? url : "");
            Log.w(TAG, warn);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
            throw new IOException("Untrusted GPU pack release URL");
        }
        String normSha = MirrorLogic.normalizeSha256Digest(expectedSha256);
        if (!GpuCatalogLogic.isValidSha256Hex(normSha)) {
            throw new IOException(I18n.t(S.turnip_err_sha256));
        }
        if (expectedSize < 0L || expectedSize > GpuCatalogLogic.MAX_PACK_BYTES) {
            throw new IOException(I18n.t(S.turnip_err_too_large));
        }

        Context a = ctx.getApplicationContext();
        File dst = new File(a.getCacheDir(),
            "gpu-pack-" + System.currentTimeMillis() + "-" + PosixFs.TMP_SEQ.incrementAndGet() + ".zip");
        String label = (displayName != null && !displayName.isEmpty()) ? displayName : "gpu-pack.zip";

        VerifiedFetch.MirrorOptions mirrorOpts = new VerifiedFetch.MirrorOptions()
            .explicitProxy(proxy)
            .candidateFilter(cand -> MirrorLogic.validateHttpRedirect(url, url, cand.url) == null)
            .onCandidateStart(cand -> {
                if (progress != null) {
                    progress.onStage(I18n.t(cand.isMirrored()
                        ? S.turnip_stage_connect_mirror : S.turnip_stage_connect_gh));
                }
            })
            .onCandidateError((cand, e) -> {
                if (e instanceof VerifiedFetch.DigestMismatchException) {
                    VerifiedFetch.DigestMismatchException dme = (VerifiedFetch.DigestMismatchException) e;
                    String warn = "SECURITY: GPU pack SHA-256 mismatch from " + cand.url
                        + " (expected=" + dme.expectedSha256 + ", got=" + dme.actualSha256 + ")";
                    Log.w(TAG, warn);
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", warn);
                }
            })
            .emptyCandidatesMessage(I18n.t(S.turnip_op_failed))
            .allFailedMessage(I18n.t(S.turnip_op_failed));

        VerifiedFetch.DownloadOptions dlOpts = new VerifiedFetch.DownloadOptions(GpuCatalogLogic.MAX_PACK_BYTES)
            .expectedSize(expectedSize)
            .expectedSha256(normSha)
            .tooLargeMessage(I18n.t(S.turnip_err_too_large))
            .sha256MismatchMessage(I18n.t(S.turnip_err_sha256))
            .progress(progress != null ? (done, denom) -> {
                progress.onProgress(done, denom);
                String sz = formatSize(done) + (denom > 0L ? (" / " + formatSize(denom)) : "");
                progress.onStage(I18n.t(S.turnip_stage_downloading, label, sz));
            } : null)
            .fileValidator(f -> {
                if (!isZipFile(f)) {
                    throw new IOException(I18n.t(S.distro_err_zip_invalid));
                }
            });

        VerifiedFetch.downloadVerifiedFileWithMirrors(a, url, dst, mirrorOpts, dlOpts, cancelTok);
        return dst;
    }

    private static String deriveCandidateSigUrl(String candidateIndexUrl) {
        if (candidateIndexUrl != null && candidateIndexUrl.endsWith("/index.json")) {
            return candidateIndexUrl + ".sig";
        }
        return GpuCatalogLogic.OFFICIAL_CATALOG_SIG_URL;
    }

    static boolean isZipFile(File f) {
        if (f == null || !f.isFile() || f.length() < 4) return false;
        byte[] head = new byte[4];
        try (FileInputStream in = new FileInputStream(f)) {
            return MirrorLogic.isZipHeader(head, in.read(head));
        } catch (IOException e) {
            return false;
        }
    }

    static String formatSize(long bytes) {
        return bytes > 0 ? InstanceStore.formatBytes(bytes) : I18n.t(S.turnip_size_unknown);
    }
}
