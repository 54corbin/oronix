package today.honkai.oronix.platform;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Scheme B external Aquicast v1 Web Client storage, manifest fetcher, and SHA-256 verified updater.
 * Stores {@code index.html}, {@code meta.json}, and {@code etag} atomically under
 * {@code <filesDir>/cast-web/}.
 */
public final class CastWebStore {
    private static final String DIR_NAME = "cast-web";
    private static final String HTML_FILE = "index.html";
    private static final String META_FILE = "meta.json";
    private static final String ETAG_FILE = "etag";
    private static final String REMOTE_CACHE_FILE = "cast-web-remote.json";
    private static final String REMOTE_ETAG_FILE = "cast-web-remote.etag";

    private static final Object OP_LOCK = new Object();
    private static final Object CACHE_LOCK = new Object();
    private static final Object REMOTE_META_LOCK = new Object();

    private static long cachedHtmlMtime = -1L;
    private static long cachedHtmlLen = -1L;
    private static long cachedMetaMtime = -1L;
    private static long cachedMetaLen = -1L;
    private static boolean cachedMetaPresent;
    private static CastWebLogic.InstalledWebMeta cachedMeta;

    private CastWebStore() {}

    private static File storeDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), DIR_NAME);
    }

    private static File htmlFile(Context ctx) {
        return new File(storeDir(ctx), HTML_FILE);
    }

    private static File metaFile(Context ctx) {
        return new File(storeDir(ctx), META_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(storeDir(ctx), ETAG_FILE);
    }

    private static File remoteCacheFile(Context ctx) {
        return new File(ctx.getApplicationContext().getCacheDir(), REMOTE_CACHE_FILE);
    }

    private static File remoteEtagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getCacheDir(), REMOTE_ETAG_FILE);
    }

    public static final class RemoteManifestMeta {
        public final String version;
        public final String sha256;
        public final long sizeBytes;
        public final String date;
        public final long checkedAtMs;

        public RemoteManifestMeta(String version, String sha256, long sizeBytes,
                                  String date, long checkedAtMs) {
            this.version = version != null ? version.trim() : "";
            this.sha256 = MirrorLogic.normalizeSha256Digest(sha256);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.date = date != null ? date.trim() : "";
            this.checkedAtMs = Math.max(0L, checkedAtMs);
        }

        public boolean isValid() {
            return !version.isEmpty() && version.length() <= 64
                && !hasControlChars(version)
                && !sha256.isEmpty()
                && sizeBytes > 0L && sizeBytes <= CastWebLogic.MAX_BUNDLE_BYTES
                && date.length() <= 128 && !hasControlChars(date);
        }

        private static boolean hasControlChars(String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < 0x20 || c == 0x7f) return true;
            }
            return false;
        }
    }

    /** Reads cached remote Aquicast manifest metadata from {@code <cacheDir>/cast-web-remote.json}, or {@code null}. */
    public static RemoteManifestMeta readCachedRemoteManifestMeta(Context ctx) {
        if (ctx == null) return null;
        File f = remoteCacheFile(ctx);
        synchronized (REMOTE_META_LOCK) {
            if (!f.isFile() || PosixFs.isSymlink(f)) return null;
            long len = f.length();
            if (len <= 0L || len > CastWebLogic.MAX_MANIFEST_BYTES) return null;
            try {
                byte[] raw = Files.readAllBytes(f.toPath());
                return parseRemoteManifestMeta(raw);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * Lightweight manifest-only check against {@link CastWebLogic#MANIFEST_URL} (never downloads {@code index.html}).
     * Uses proxy, GitHub mirror failover, PAT, SSRF validation, and conditional {@code If-None-Match} ETag.
     */
    public static RemoteManifestMeta checkLatestManifestMeta(Context ctx, HttpClient.CancelToken cancel)
            throws IOException {
        if (ctx == null) throw new IOException("Context is null");
        if (cancel != null) cancel.check();
        Context app = ctx.getApplicationContext();

        RemoteManifestMeta cached = readCachedRemoteManifestMeta(app);
        String savedEtag = "";
        if (cached != null) {
            File ef = remoteEtagFile(app);
            synchronized (REMOTE_META_LOCK) {
                if (ef.isFile() && !PosixFs.isSymlink(ef) && ef.length() > 0L && ef.length() <= 4096L) {
                    savedEtag = MirrorLogic.sanitizeHeaderValue(PosixFs.readTrimmed(ef));
                }
            }
        }

        final String ifNoneMatch = savedEtag;
        final CastWebLogic.WebManifest[] parsedRef = { null };
        VerifiedFetch.FetchResult res = VerifiedFetch.fetchConditionalBytesWithMirrors(
            app,
            CastWebLogic.MANIFEST_URL,
            new VerifiedFetch.MirrorOptions()
                .emptyCandidatesMessage(I18n.t(S.setsec_cast_web_err_manifest))
                .allFailedMessage(I18n.t(S.setsec_cast_web_err_manifest)),
            new VerifiedFetch.FetchOptions(CastWebLogic.MAX_MANIFEST_BYTES)
                .accept("application/json, */*;q=0.8")
                .ifNoneMatch(ifNoneMatch.isEmpty() ? null : ifNoneMatch)
                .maxRedirectHops(CastWebLogic.MAX_REDIRECT_HOPS)
                .etagFirstHopOnly(true)
                .requirePublicDns(true)
                .hopValidatorFactory(CastWebStore::redirectHopValidator)
                .payloadValidator(r -> {
                    if (r.notModified && cached != null) {
                        parsedRef[0] = null;
                        return;
                    }
                    parsedRef[0] = parseManifestOrThrow(r.utf8());
                }),
            cancel);

        long now = System.currentTimeMillis();
        if (res.notModified && cached != null) {
            RemoteManifestMeta refreshed = new RemoteManifestMeta(
                cached.version, cached.sha256, cached.sizeBytes, cached.date, now);
            String effEtag = !res.etag.isEmpty() ? res.etag : ifNoneMatch;
            persistRemoteManifestMeta(app, refreshed, effEtag);
            return refreshed;
        }
        CastWebLogic.WebManifest parsed = parsedRef[0];
        if (parsed == null) {
            throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
        }
        RemoteManifestMeta meta = new RemoteManifestMeta(
            parsed.version, parsed.sha256, parsed.size, parsed.updatedAt, now);
        persistRemoteManifestMeta(app, meta, res.etag);
        return meta;
    }

    private static void persistRemoteManifestMeta(Context app, RemoteManifestMeta meta, String etag) {
        if (app == null || meta == null || !meta.isValid()) return;
        File cf = remoteCacheFile(app);
        File ef = remoteEtagFile(app);
        String json = serializeRemoteManifestMeta(meta) + "\n";
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        synchronized (REMOTE_META_LOCK) {
            try {
                PosixFs.writePrivateTextIfChanged(cf, json, 0600);
                if (!cleanEtag.isEmpty()) {
                    PosixFs.writePrivateTextIfChanged(ef, cleanEtag + "\n", 0600);
                } else {
                    PosixFs.removeIfFileOrSymlink(ef);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static String serializeRemoteManifestMeta(RemoteManifestMeta meta) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"version\":");
        CastProtocolLogic.appendJsonString(sb, meta.version);
        sb.append(",\"sha256\":");
        CastProtocolLogic.appendJsonString(sb, meta.sha256);
        sb.append(",\"sizeBytes\":").append(meta.sizeBytes)
          .append(",\"date\":");
        CastProtocolLogic.appendJsonString(sb, meta.date);
        sb.append(",\"checkedAtMs\":").append(meta.checkedAtMs)
          .append('}');
        return sb.toString();
    }

    private static RemoteManifestMeta parseRemoteManifestMeta(byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > CastWebLogic.MAX_MANIFEST_BYTES) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') return null;
            js.expect('{');
            String version = "";
            String sha256 = "";
            long sizeBytes = 0L;
            String date = "";
            long checkedAtMs = 0L;
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("version".equals(k) && js.peekNonWs() == '"') version = js.readString();
                else if ("sha256".equals(k) && js.peekNonWs() == '"') sha256 = js.readString();
                else if ("sizeBytes".equals(k)) sizeBytes = js.readLongOrSkip();
                else if ("date".equals(k) && js.peekNonWs() == '"') date = js.readString();
                else if ("checkedAtMs".equals(k)) checkedAtMs = js.readLongOrSkip();
                else js.skipValue(0);
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            if (js.peekNonWs() >= 0) return null;
            if (checkedAtMs < 0L || date.length() > 128) return null;
            RemoteManifestMeta meta = new RemoteManifestMeta(version, sha256, sizeBytes, date, checkedAtMs);
            return meta.isValid() ? meta : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    public static boolean isInstalled(Context ctx) {
        if (ctx == null) return false;
        File html = htmlFile(ctx);
        if (!html.isFile() || PosixFs.isSymlink(html)) return false;
        long len = html.length();
        return len > 0L && len <= CastWebLogic.MAX_BUNDLE_BYTES;
    }

    /**
     * Returns installed metadata when {@code index.html} exists and is within size bounds, or
     * {@code null} when not installed. If {@code index.html} exists without valid matching
     * {@code meta.json} (e.g. manual dev push), returns a synthetic local fallback metadata object.
     */
    public static CastWebLogic.InstalledWebMeta readInstalledMeta(Context ctx) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        File html = htmlFile(app);
        if (!html.isFile() || PosixFs.isSymlink(html)) {
            clearMetaCache();
            return null;
        }
        long htmlLen = html.length();
        if (htmlLen <= 0L || htmlLen > CastWebLogic.MAX_BUNDLE_BYTES) {
            clearMetaCache();
            return null;
        }
        long htmlMtime = html.lastModified();
        File mf = metaFile(app);
        boolean mfPresent = mf.isFile() && !PosixFs.isSymlink(mf);
        long mfLen = mfPresent ? mf.length() : -1L;
        long mfMtime = mfPresent ? mf.lastModified() : -1L;

        synchronized (CACHE_LOCK) {
            if (cachedMeta != null
                    && cachedHtmlLen == htmlLen && cachedHtmlMtime == htmlMtime
                    && cachedMetaPresent == mfPresent
                    && cachedMetaLen == mfLen && cachedMetaMtime == mfMtime) {
                return cachedMeta;
            }
        }

        CastWebLogic.InstalledWebMeta parsed = null;
        if (mfPresent && mfLen > 0L && mfLen <= CastWebLogic.MAX_MANIFEST_BYTES) {
            try {
                String raw = new String(Files.readAllBytes(mf.toPath()), StandardCharsets.UTF_8);
                CastWebLogic.InstalledWebMeta cand = CastWebLogic.parseInstalledMeta(raw);
                if (cand != null && cand.size == htmlLen) {
                    parsed = cand;
                }
            } catch (Throwable ignored) {}
        }
        if (parsed == null) {
            parsed = new CastWebLogic.InstalledWebMeta(
                "local", "", htmlLen, CastWebLogic.PROTOCOL_MAJOR, "", Math.max(0L, htmlMtime));
        }

        synchronized (CACHE_LOCK) {
            cachedHtmlLen = htmlLen;
            cachedHtmlMtime = htmlMtime;
            cachedMetaPresent = mfPresent;
            cachedMetaLen = mfLen;
            cachedMetaMtime = mfMtime;
            cachedMeta = parsed;
        }
        return parsed;
    }

    public static byte[] readInstalledHtml(Context ctx) {
        if (ctx == null) return null;
        File html = htmlFile(ctx);
        if (!html.isFile() || PosixFs.isSymlink(html)) return null;
        long len = html.length();
        if (len <= 0L || len > CastWebLogic.MAX_BUNDLE_BYTES) return null;
        try {
            byte[] bytes = Files.readAllBytes(html.toPath());
            return CastWebLogic.isValidHtmlBundle(bytes) ? bytes : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static final class UpdateResult {
        public final CastWebLogic.InstalledWebMeta meta;
        public final boolean updated;

        public UpdateResult(CastWebLogic.InstalledWebMeta meta, boolean updated) {
            this.meta = meta;
            this.updated = updated;
        }
    }

    public static UpdateResult downloadOrUpdateWithStatus(Context ctx, HttpClient.CancelToken cancel,
                                                          InstanceProvisioner.InstallListener progress)
            throws Exception {
        if (ctx == null) throw new IOException("Context is null");
        if (cancel != null) cancel.check();
        Context app = ctx.getApplicationContext();

        synchronized (OP_LOCK) {
            if (cancel != null) cancel.check();
            File dir = storeDir(app);
            if (!PosixFs.ensurePrivateDirNoFollow(dir, 0700)) {
                throw new IOException("Failed to prepare cast-web storage directory");
            }

            File html = htmlFile(app);
            File mf = metaFile(app);
            File ef = etagFile(app);

            byte[] existingBytes = readInstalledHtml(app);
            String existingSha = (existingBytes != null) ? PosixFs.fileSha256(html) : "";
            CastWebLogic.InstalledWebMeta installed = (existingBytes != null) ? readInstalledMeta(app) : null;
            boolean hasVerifiedInstalled = installed != null
                && !existingSha.isEmpty()
                && existingSha.equalsIgnoreCase(installed.sha256)
                && installed.protocolMajor == CastWebLogic.PROTOCOL_MAJOR;
            String savedEtag = hasVerifiedInstalled ? PosixFs.readTrimmed(ef) : "";

            if (progress != null) progress.onStage(I18n.t(S.setsec_cast_web_stage_manifest), 10);

            final CastWebLogic.WebManifest[] manifestRef = { null };
            VerifiedFetch.FetchResult manifestRes = VerifiedFetch.fetchConditionalBytesWithMirrors(
                app,
                CastWebLogic.MANIFEST_URL,
                new VerifiedFetch.MirrorOptions()
                    .emptyCandidatesMessage(I18n.t(S.setsec_cast_web_err_manifest))
                    .allFailedMessage(I18n.t(S.setsec_cast_web_err_manifest)),
                new VerifiedFetch.FetchOptions(CastWebLogic.MAX_MANIFEST_BYTES)
                    .accept("application/json, */*;q=0.8")
                    .ifNoneMatch(savedEtag.isEmpty() ? null : savedEtag)
                    .maxRedirectHops(CastWebLogic.MAX_REDIRECT_HOPS)
                    .etagFirstHopOnly(true)
                    .requirePublicDns(true)
                    .hopValidatorFactory(CastWebStore::redirectHopValidator)
                    .payloadValidator(r -> {
                        if (r.notModified && hasVerifiedInstalled) {
                            manifestRef[0] = null;
                            return;
                        }
                        manifestRef[0] = parseManifestOrThrow(r.utf8());
                    }),
                cancel);
            if (manifestRes.notModified && hasVerifiedInstalled) {
                if (!manifestRes.etag.isEmpty()) {
                    PosixFs.writePrivateBytesAtomic(ef,
                        (manifestRes.etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                }
                if (progress != null) progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
                return new UpdateResult(installed, false);
            }
            CastWebLogic.WebManifest manifest = manifestRef[0];
            if (manifest == null) {
                throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
            }
            String manifestEtag = manifestRes.etag;
            persistRemoteManifestMeta(app,
                new RemoteManifestMeta(manifest.version, manifest.sha256, manifest.size,
                    manifest.updatedAt, System.currentTimeMillis()),
                manifestEtag);

            /* Already installed with matching verified SHA-256 and valid HTML: refresh meta/etag only. */
            if (existingBytes != null
                    && existingBytes.length == manifest.size
                    && !existingSha.isEmpty()
                    && existingSha.equals(manifest.sha256)) {
                CastWebLogic.InstalledWebMeta refreshed = new CastWebLogic.InstalledWebMeta(
                    manifest.version, manifest.sha256, manifest.size, manifest.protocolMajor,
                    manifest.updatedAt,
                    (installed != null && installed.installedAtMs > 0L)
                        ? installed.installedAtMs : System.currentTimeMillis());
                PosixFs.writePrivateBytesAtomic(mf,
                    (CastWebLogic.serializeInstalledMeta(refreshed) + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                if (!manifestEtag.isEmpty()) {
                    PosixFs.writePrivateBytesAtomic(ef,
                        (manifestEtag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                } else {
                    ef.delete();
                }
                clearMetaCache();
                if (progress != null) progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
                boolean versionChanged = installed == null || !manifest.version.equals(installed.version);
                return new UpdateResult(refreshed, versionChanged);
            }

            /* Download verified HTML bundle to temp file in same directory, then atomic Os.rename. */
            File tmp = new File(dir, "." + HTML_FILE + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
            boolean committed = false;
            try {
                VerifiedFetch.DownloadOptions dlOpts = new VerifiedFetch.DownloadOptions(CastWebLogic.MAX_BUNDLE_BYTES)
                    .accept("text/html, */*;q=0.8")
                    .expectedSize(manifest.size)
                    .expectedSha256(manifest.sha256)
                    .tooLargeMessage(I18n.t(S.setsec_cast_web_err_size))
                    .sizeMismatchMessage(I18n.t(S.setsec_cast_web_err_size))
                    .sha256MismatchMessage(I18n.t(S.setsec_cast_web_err_sha256))
                    .maxRedirectHops(CastWebLogic.MAX_REDIRECT_HOPS)
                    .requirePublicDns(true)
                    .hopValidatorFactory(CastWebStore::redirectHopValidator)
                    .progressStepBytes(16384L)
                    .progress(progress != null ? (done, denom) -> {
                        int pct = denom > 0L ? (20 + (int) Math.min(65L, (done * 65L) / denom)) : 40;
                        String sz = InstanceStore.formatBytes(done)
                            + (denom > 0L ? (" / " + InstanceStore.formatBytes(denom)) : "");
                        progress.onStage(I18n.t(S.setsec_cast_web_stage_download, sz), pct);
                    } : null)
                    .fileValidator(f -> {
                        if (progress != null) progress.onStage(I18n.t(S.setsec_cast_web_stage_verify), 90);
                        byte[] bytes = Files.readAllBytes(f.toPath());
                        if (!CastWebLogic.isValidHtmlBundle(bytes)) {
                            throw new IOException(I18n.t(S.setsec_cast_web_err_bundle));
                        }
                    });
                VerifiedFetch.downloadVerifiedFileWithMirrors(
                    app,
                    manifest.url,
                    tmp,
                    new VerifiedFetch.MirrorOptions()
                        .emptyCandidatesMessage(I18n.t(S.setsec_cast_web_err_bundle))
                        .allFailedMessage(I18n.t(S.setsec_cast_web_err_bundle)),
                    dlOpts,
                    cancel);
                try {
                    Os.rename(tmp.getPath(), html.getPath());
                    committed = true;
                } catch (ErrnoException ee) {
                    throw new IOException("Atomic rename failed: " + ee.getMessage(), ee);
                }
            } finally {
                if (!committed) PosixFs.removeIfFileOrSymlink(tmp);
            }

            CastWebLogic.InstalledWebMeta meta = new CastWebLogic.InstalledWebMeta(
                manifest.version, manifest.sha256, manifest.size,
                manifest.protocolMajor, manifest.updatedAt, System.currentTimeMillis());
            PosixFs.writePrivateBytesAtomic(mf,
                (CastWebLogic.serializeInstalledMeta(meta) + "\n").getBytes(StandardCharsets.UTF_8), 0600);
            if (!manifestEtag.isEmpty()) {
                PosixFs.writePrivateBytesAtomic(ef,
                    (manifestEtag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
            } else {
                ef.delete();
            }
            clearMetaCache();

            AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast",
                "Installed Aquicast Web Client " + meta.version + " (" + meta.size + " B)");
            if (progress != null) progress.onStage(I18n.t(S.setsec_stor_dl_done), 100);
            return new UpdateResult(meta, true);
        }
    }

    public static void removeInstalled(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (OP_LOCK) {
            PosixFs.removeIfFileOrSymlink(htmlFile(app));
            PosixFs.removeIfFileOrSymlink(metaFile(app));
            PosixFs.removeIfFileOrSymlink(etagFile(app));
            clearMetaCache();
        }
        AppLogStore.append("", AppLogStore.CAT_EVENT, "aquicast", "Removed cached Aquicast Web Client");
    }

    private static HttpClient.HopValidator redirectHopValidator(GithubMirrorPolicy.CandidateUrl cand) {
        boolean allowMirror = cand != null && cand.isMirrored();
        return (init, cur, next) -> CastWebLogic.isAllowedRedirectUrl(next, allowMirror)
            ? null : "Blocked unsafe redirect target";
    }

    private static CastWebLogic.WebManifest parseManifestOrThrow(String body) throws IOException {
        CastWebLogic.WebManifest parsed = CastWebLogic.parseManifest(body);
        if (parsed != null) return parsed;
        int badProto = peekIncompatibleProtocolMajor(body);
        if (badProto > 0) {
            throw new IOException(I18n.t(
                S.setsec_cast_web_err_proto, badProto, CastWebLogic.PROTOCOL_MAJOR));
        }
        throw new IOException(I18n.t(S.setsec_cast_web_err_manifest));
    }

    /** Extracts a positive incompatible {@code protocolMajor != PROTOCOL_MAJOR} when present in JSON. */
    private static int peekIncompatibleProtocolMajor(String json) {
        if (json == null || json.isEmpty()) return 0;
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        if (raw.length > CastWebLogic.MAX_MANIFEST_BYTES) return 0;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') return 0;
            js.expect('{');
            int found = 0;
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("protocolMajor".equals(k)) {
                    found = (int) js.readLongOrSkip();
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            return (found > 0 && found != CastWebLogic.PROTOCOL_MAJOR) ? found : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void clearMetaCache() {
        synchronized (CACHE_LOCK) {
            cachedHtmlMtime = -1L;
            cachedHtmlLen = -1L;
            cachedMetaMtime = -1L;
            cachedMetaLen = -1L;
            cachedMetaPresent = false;
            cachedMeta = null;
        }
    }
}
