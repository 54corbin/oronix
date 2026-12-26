package today.honkai.oronix.core;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Shared verified HTTP/GitHub-mirror fetch primitives:
 * mirror failover with public-mirror cooldown tracking, conditional ETag small-payload fetches,
 * and single-pass streaming SHA-256 verified file downloads via {@code O_EXCL | O_NOFOLLOW}.
 */
public final class VerifiedFetch {
    private VerifiedFetch() {}

    /* ======================== RESULT & EXCEPTION MODELS ======================== */

    public static final class FetchResult {
        public final boolean notModified;
        public final byte[] bytes;
        public final String etag;

        public FetchResult(boolean notModified, byte[] bytes, String etag) {
            this.notModified = notModified;
            this.bytes = bytes != null ? bytes : new byte[0];
            this.etag = etag != null ? etag : "";
        }

        public String utf8() {
            return bytes.length == 0 ? "" : new String(bytes, StandardCharsets.UTF_8);
        }
    }

    public static final class DownloadResult {
        public final long bytesWritten;
        public final String sha256Hex;

        public DownloadResult(long bytesWritten, String sha256Hex) {
            this.bytesWritten = bytesWritten;
            this.sha256Hex = sha256Hex != null ? sha256Hex : "";
        }
    }

    /** Thrown when a verified file download completes with a SHA-256 digest mismatch. */
    public static final class DigestMismatchException extends IOException {
        public final String expectedSha256;
        public final String actualSha256;

        public DigestMismatchException(String message, String expectedSha256, String actualSha256) {
            super(message);
            this.expectedSha256 = expectedSha256 != null ? expectedSha256 : "";
            this.actualSha256 = actualSha256 != null ? actualSha256 : "";
        }
    }

    /* ======================== CALLBACKS & OPTIONS ======================== */

    public interface CandidateAction<T> {
        T run(GithubMirrorPolicy.CandidateUrl candidate, Proxy proxy, int connectTimeoutMs) throws IOException;
    }

    public interface PayloadValidator {
        void validate(FetchResult result) throws IOException;
    }

    public interface FileValidator {
        void validate(File file) throws IOException;
    }

    public static final class MirrorOptions {
        public String proxyOverride;
        public Proxy explicitProxy;
        public boolean bypassCooldown;
        public boolean mirroredOnly;
        public boolean requireHttpsCandidate;
        public Predicate<GithubMirrorPolicy.CandidateUrl> candidateFilter;
        public Predicate<IOException> nonRetryableError;
        public Predicate<IOException> skipCooldownOnError;
        public Consumer<GithubMirrorPolicy.CandidateUrl> onCandidateStart;
        public BiConsumer<GithubMirrorPolicy.CandidateUrl, IOException> onCandidateError;
        public String emptyCandidatesMessage;
        public String allFailedMessage;

        public MirrorOptions() {}

        public MirrorOptions proxyOverride(String v) { this.proxyOverride = v; return this; }
        public MirrorOptions explicitProxy(Proxy v) { this.explicitProxy = v; return this; }
        public MirrorOptions bypassCooldown(boolean v) { this.bypassCooldown = v; return this; }
        public MirrorOptions mirroredOnly(boolean v) { this.mirroredOnly = v; return this; }
        public MirrorOptions requireHttpsCandidate(boolean v) { this.requireHttpsCandidate = v; return this; }
        public MirrorOptions candidateFilter(Predicate<GithubMirrorPolicy.CandidateUrl> v) { this.candidateFilter = v; return this; }
        public MirrorOptions nonRetryableError(Predicate<IOException> v) { this.nonRetryableError = v; return this; }
        public MirrorOptions skipCooldownOnError(Predicate<IOException> v) { this.skipCooldownOnError = v; return this; }
        public MirrorOptions onCandidateStart(Consumer<GithubMirrorPolicy.CandidateUrl> v) { this.onCandidateStart = v; return this; }
        public MirrorOptions onCandidateError(BiConsumer<GithubMirrorPolicy.CandidateUrl, IOException> v) { this.onCandidateError = v; return this; }
        public MirrorOptions emptyCandidatesMessage(String v) { this.emptyCandidatesMessage = v; return this; }
        public MirrorOptions allFailedMessage(String v) { this.allFailedMessage = v; return this; }
    }

    public static final class FetchOptions {
        public String accept = MirrorLogic.ACCEPT_ANY;
        public String ifNoneMatch;
        public int maxBytes;
        public int connectTimeoutMs = 15000;
        public String tooLargeMessage;
        public boolean identityEncoding;
        public boolean retryTransient5xx;
        public int maxRedirectHops = 8;
        public boolean etagFirstHopOnly;
        public boolean requirePublicDns;
        public HttpClient.HopValidator hopValidator;
        public Function<GithubMirrorPolicy.CandidateUrl, HttpClient.HopValidator> hopValidatorFactory;
        public HttpClient.DlProgress progress;
        public PayloadValidator payloadValidator;

        public FetchOptions(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        public FetchOptions accept(String v) { this.accept = v; return this; }
        public FetchOptions ifNoneMatch(String v) { this.ifNoneMatch = v; return this; }
        public FetchOptions connectTimeoutMs(int v) { this.connectTimeoutMs = v; return this; }
        public FetchOptions tooLargeMessage(String v) { this.tooLargeMessage = v; return this; }
        public FetchOptions identityEncoding(boolean v) { this.identityEncoding = v; return this; }
        public FetchOptions retryTransient5xx(boolean v) { this.retryTransient5xx = v; return this; }
        public FetchOptions maxRedirectHops(int v) { this.maxRedirectHops = v; return this; }
        public FetchOptions etagFirstHopOnly(boolean v) { this.etagFirstHopOnly = v; return this; }
        public FetchOptions requirePublicDns(boolean v) { this.requirePublicDns = v; return this; }
        public FetchOptions hopValidator(HttpClient.HopValidator v) { this.hopValidator = v; return this; }
        public FetchOptions hopValidatorFactory(Function<GithubMirrorPolicy.CandidateUrl, HttpClient.HopValidator> v) {
            this.hopValidatorFactory = v;
            return this;
        }
        public FetchOptions progress(HttpClient.DlProgress v) { this.progress = v; return this; }
        public FetchOptions payloadValidator(PayloadValidator v) { this.payloadValidator = v; return this; }
    }

    public static final class DownloadOptions {
        public String accept = MirrorLogic.ACCEPT_ANY;
        public int connectTimeoutMs = 15000;
        public long maxBytes;
        public long expectedSize;
        public String expectedSha256;
        public int fileMode = 0600;
        public boolean allowEmpty;
        public String tooLargeMessage;
        public String sizeMismatchMessage;
        public String sha256MismatchMessage;
        public int maxRedirectHops = 8;
        public boolean identityEncoding;
        public boolean requirePublicDns;
        public HttpClient.HopValidator hopValidator;
        public Function<GithubMirrorPolicy.CandidateUrl, HttpClient.HopValidator> hopValidatorFactory;
        public HttpClient.DlProgress progress;
        public long progressStepBytes = 65536L;
        public FileValidator fileValidator;

        public DownloadOptions(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        public DownloadOptions accept(String v) { this.accept = v; return this; }
        public DownloadOptions connectTimeoutMs(int v) { this.connectTimeoutMs = v; return this; }
        public DownloadOptions expectedSize(long v) { this.expectedSize = v; return this; }
        public DownloadOptions expectedSha256(String v) { this.expectedSha256 = v; return this; }
        public DownloadOptions fileMode(int v) { this.fileMode = v; return this; }
        public DownloadOptions allowEmpty(boolean v) { this.allowEmpty = v; return this; }
        public DownloadOptions tooLargeMessage(String v) { this.tooLargeMessage = v; return this; }
        public DownloadOptions sizeMismatchMessage(String v) { this.sizeMismatchMessage = v; return this; }
        public DownloadOptions sha256MismatchMessage(String v) { this.sha256MismatchMessage = v; return this; }
        public DownloadOptions maxRedirectHops(int v) { this.maxRedirectHops = v; return this; }
        public DownloadOptions identityEncoding(boolean v) { this.identityEncoding = v; return this; }
        public DownloadOptions requirePublicDns(boolean v) { this.requirePublicDns = v; return this; }
        public DownloadOptions hopValidator(HttpClient.HopValidator v) { this.hopValidator = v; return this; }
        public DownloadOptions hopValidatorFactory(Function<GithubMirrorPolicy.CandidateUrl, HttpClient.HopValidator> v) {
            this.hopValidatorFactory = v;
            return this;
        }
        public DownloadOptions progress(HttpClient.DlProgress v) { this.progress = v; return this; }
        public DownloadOptions progressStepBytes(long v) { this.progressStepBytes = v; return this; }
        public DownloadOptions fileValidator(FileValidator v) { this.fileValidator = v; return this; }
    }

    /* ======================== COOLDOWN TRACKING ======================== */

    public static void recordMirrorOk(GithubMirrorPolicy.CandidateUrl cand) {
        if (cand != null && cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordSuccess(cand.mirrorPrefix);
        }
    }

    public static void recordMirrorFail(GithubMirrorPolicy.CandidateUrl cand) {
        if (cand != null && cand.isMirrored() && GithubMirrorPolicy.isPublicGithubMirror(cand.mirrorPrefix)) {
            GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN.recordFailure(cand.mirrorPrefix, System.currentTimeMillis());
        }
    }

    /* ======================== MIRROR FAILOVER RUNNER ======================== */

    public static <T> T runWithMirrors(Context ctx, String targetUrl, MirrorOptions opts,
                                       HttpClient.CancelToken cancel,
                                       CandidateAction<T> action) throws IOException {
        if (cancel != null) cancel.check();
        if (ctx == null) throw new IOException("Context is null");
        if (action == null) throw new IOException("Candidate action is null");
        Context app = ctx.getApplicationContext();

        final Proxy proxy;
        final String effProxySpec;
        if (opts != null && opts.explicitProxy != null) {
            proxy = opts.explicitProxy;
            effProxySpec = "explicit-proxy";
        } else {
            String ov = (opts != null && opts.proxyOverride != null) ? opts.proxyOverride.trim() : "";
            effProxySpec = !ov.isEmpty() ? ov : PrefsStore.getProxy(app);
            proxy = HttpClient.parseProxy(effProxySpec);
        }

        boolean bypassCooldown = opts != null && opts.bypassCooldown;
        List<GithubMirrorPolicy.CandidateUrl> candidates = PrefsStore.githubCandidateUrls(
            app, targetUrl, effProxySpec, bypassCooldown);
        if (candidates.isEmpty()) {
            String emptyMsg = (opts != null && opts.emptyCandidatesMessage != null && !opts.emptyCandidatesMessage.isEmpty())
                ? opts.emptyCandidatesMessage : "No candidate URL";
            throw new IOException(emptyMsg);
        }

        boolean mirroredOnly = opts != null && opts.mirroredOnly;
        boolean requireHttps = opts != null && opts.requireHttpsCandidate;
        IOException lastErr = null;
        boolean attempted = false;

        for (GithubMirrorPolicy.CandidateUrl cand : candidates) {
            if (cancel != null) cancel.check();
            if (mirroredOnly && !cand.isMirrored()) continue;
            if (requireHttps && MirrorLogic.validateHttpRedirect(
                    "https://github.com/", "https://github.com/", cand.url) != null) {
                continue;
            }
            if (opts != null && opts.candidateFilter != null && !opts.candidateFilter.test(cand)) {
                continue;
            }
            attempted = true;
            if (opts != null && opts.onCandidateStart != null) {
                opts.onCandidateStart.accept(cand);
            }
            int timeout = cand.isMirrored() ? GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS : 15000;
            try {
                T res = action.run(cand, proxy, timeout);
                recordMirrorOk(cand);
                return res;
            } catch (HttpClient.CancelledException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) {
                    throw new HttpClient.CancelledException();
                }
                if (opts != null && opts.nonRetryableError != null && opts.nonRetryableError.test(e)) {
                    throw e;
                }
                boolean skipCooldown = opts != null && opts.skipCooldownOnError != null
                    && opts.skipCooldownOnError.test(e);
                if (!skipCooldown) {
                    recordMirrorFail(cand);
                }
                if (opts != null && opts.onCandidateError != null) {
                    opts.onCandidateError.accept(cand, e);
                }
                lastErr = e;
            }
        }
        if (lastErr != null) throw lastErr;
        if (!attempted && opts != null && opts.emptyCandidatesMessage != null && !opts.emptyCandidatesMessage.isEmpty()) {
            throw new IOException(opts.emptyCandidatesMessage);
        }
        String failMsg = (opts != null && opts.allFailedMessage != null && !opts.allFailedMessage.isEmpty())
            ? opts.allFailedMessage : "Download failed";
        throw new IOException(failMsg);
    }

    /* ======================== CONDITIONAL SMALL-PAYLOAD FETCH ======================== */

    /** Single-URL conditional small-payload fetch (suitable inside custom mirror loops such as dual index+sig fetches). */
    public static FetchResult fetchConditionalBytes(Context ctx, String url, Proxy proxy,
                                                    FetchOptions opts,
                                                    HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        int timeout = (opts != null && opts.connectTimeoutMs > 0) ? opts.connectTimeoutMs : 15000;
        HttpClient.HopValidator validator = opts != null ? opts.hopValidator : null;
        return fetchConditionalBytesInternal(app, url, proxy, opts, timeout, validator, cancel);
    }

    /** Full GitHub mirror-failover conditional small-payload fetch with optional payload validation per candidate. */
    public static FetchResult fetchConditionalBytesWithMirrors(Context ctx, String targetUrl,
                                                               MirrorOptions mirrorOpts,
                                                               FetchOptions fetchOpts,
                                                               HttpClient.CancelToken cancel) throws IOException {
        if (fetchOpts == null || fetchOpts.maxBytes <= 0) {
            throw new IOException("Invalid maxBytes for conditional fetch");
        }
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        return runWithMirrors(ctx, targetUrl, mirrorOpts, cancel, (cand, proxy, timeout) -> {
            HttpClient.HopValidator validator = fetchOpts.hopValidatorFactory != null
                ? fetchOpts.hopValidatorFactory.apply(cand)
                : fetchOpts.hopValidator;
            return fetchConditionalBytesInternal(app, cand.url, proxy, fetchOpts, timeout, validator, cancel);
        });
    }

    private static FetchResult fetchConditionalBytesInternal(Context app, String urlStr, Proxy proxy,
                                                             FetchOptions opts, int connectTimeoutMs,
                                                             HttpClient.HopValidator hopValidator,
                                                             HttpClient.CancelToken cancel) throws IOException {
        if (opts == null || opts.maxBytes <= 0) {
            throw new IOException("Invalid maxBytes for conditional fetch");
        }
        int maxAttempts = opts.retryTransient5xx ? 3 : 1;
        String accept = (opts.accept != null && !opts.accept.isEmpty()) ? opts.accept : MirrorLogic.ACCEPT_ANY;
        HttpClient.OpenOptions openOpts = new HttpClient.OpenOptions()
            .connectTimeoutMs(connectTimeoutMs)
            .maxRedirectHops(opts.maxRedirectHops)
            .identityEncoding(opts.identityEncoding)
            .etagFirstHopOnly(opts.etagFirstHopOnly)
            .requirePublicDns(opts.requirePublicDns)
            .hopValidator(hopValidator);
        String limitMsg = (opts.tooLargeMessage != null && !opts.tooLargeMessage.isEmpty())
            ? opts.tooLargeMessage
            : I18n.t(S.distro_err_response_too_large, urlStr);

        FetchResult result = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (cancel != null) cancel.check();
            HttpURLConnection conn;
            try {
                conn = HttpClient.openFollowingRedirects(
                    app, urlStr, proxy, accept, opts.ifNoneMatch, null, openOpts, cancel);
            } catch (HttpClient.HttpStatusException hse) {
                boolean retryable = hse.statusCode == 502 || hse.statusCode == 503 || hse.statusCode == 504;
                if (retryable && attempt + 1 < maxAttempts) {
                    sleepRetryBackoff(attempt, cancel);
                    continue;
                }
                throw hse;
            }
            try {
                if (conn.getResponseCode() == 304) {
                    result = new FetchResult(true, null,
                        MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag")));
                    break;
                }
                long cl = conn.getContentLengthLong();
                if (cl > opts.maxBytes) {
                    throw new IOException(limitMsg);
                }
                String etag = MirrorLogic.sanitizeHeaderValue(conn.getHeaderField("ETag"));
                byte[] body;
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                    if (opts.progress == null) {
                        body = PosixFs.readCappedBytes(in, opts.maxBytes, cancel, limitMsg);
                    } else {
                        body = readCappedBytesWithProgress(in, opts.maxBytes, cl, cancel, limitMsg, opts.progress);
                    }
                }
                result = new FetchResult(false, body, etag);
                break;
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                throw e;
            } finally {
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                conn.disconnect();
            }
        }
        if (result == null) {
            throw new IOException("Empty fetch result");
        }
        if (opts.payloadValidator != null) {
            opts.payloadValidator.validate(result);
        }
        return result;
    }

    private static byte[] readCappedBytesWithProgress(InputStream in, int maxBytes, long contentLen,
                                                      HttpClient.CancelToken cancel, String limitMsg,
                                                      HttpClient.DlProgress progress) throws IOException {
        if (cancel != null) cancel.check();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buf = new byte[8192];
        long total = contentLen > 0L ? contentLen : -1L;
        int n;
        while ((n = in.read(buf)) > 0) {
            if (cancel != null) cancel.check();
            if (n > maxBytes - bos.size()) {
                throw new IOException(limitMsg);
            }
            bos.write(buf, 0, n);
            progress.onBytes(bos.size(), total);
        }
        if (cancel != null) cancel.check();
        return bos.toByteArray();
    }

    private static void sleepRetryBackoff(int attempt, HttpClient.CancelToken cancel) throws HttpClient.CancelledException {
        long ms = attempt == 0 ? 350L : 700L;
        long deadline = System.currentTimeMillis() + ms;
        while (true) {
            if (cancel != null) cancel.check();
            long rem = deadline - System.currentTimeMillis();
            if (rem <= 0L) return;
            try {
                Thread.sleep(Math.min(rem, 50L));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (cancel != null) cancel.check();
                return;
            }
        }
    }

    /* ======================== STREAMING VERIFIED FILE DOWNLOAD ======================== */

    /**
     * Single-URL single-pass streaming download with {@code O_EXCL | O_NOFOLLOW}, size caps,
     * fsync, constant-time SHA-256 verification, optional post-download file validation, and
     * unconditional cleanup of {@code dest} on any error or cancel.
     */
    public static DownloadResult downloadVerifiedFile(Context ctx, String url, File dest, Proxy proxy,
                                                      DownloadOptions opts,
                                                      HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        int timeout = (opts != null && opts.connectTimeoutMs > 0) ? opts.connectTimeoutMs : 15000;
        HttpClient.HopValidator validator = opts != null ? opts.hopValidator : null;
        return downloadVerifiedFileInternal(app, url, dest, proxy, opts, timeout, validator, cancel);
    }

    /** Full GitHub mirror-failover single-pass streaming verified file download. */
    public static DownloadResult downloadVerifiedFileWithMirrors(Context ctx, String targetUrl, File dest,
                                                                 MirrorOptions mirrorOpts,
                                                                 DownloadOptions downloadOpts,
                                                                 HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        return runWithMirrors(ctx, targetUrl, mirrorOpts, cancel, (cand, proxy, timeout) -> {
            HttpClient.HopValidator validator = (downloadOpts != null && downloadOpts.hopValidatorFactory != null)
                ? downloadOpts.hopValidatorFactory.apply(cand)
                : (downloadOpts != null ? downloadOpts.hopValidator : null);
            return downloadVerifiedFileInternal(app, cand.url, dest, proxy, downloadOpts, timeout, validator, cancel);
        });
    }

    private static DownloadResult downloadVerifiedFileInternal(Context app, String urlStr, File dest, Proxy proxy,
                                                               DownloadOptions opts, int connectTimeoutMs,
                                                               HttpClient.HopValidator hopValidator,
                                                               HttpClient.CancelToken cancel) throws IOException {
        if (cancel != null) cancel.check();
        if (dest == null) throw new IOException("Destination file is null");
        long maxBytes = opts != null ? opts.maxBytes : 0L;
        long expectedSize = opts != null ? opts.expectedSize : 0L;
        int mode = (opts != null && opts.fileMode > 0) ? opts.fileMode : 0600;
        long step = (opts != null && opts.progressStepBytes > 0L) ? opts.progressStepBytes : 65536L;

        String normExpectedSha = "";
        byte[] expectedDigest = null;
        if (opts != null && opts.expectedSha256 != null && !opts.expectedSha256.trim().isEmpty()) {
            normExpectedSha = MirrorLogic.normalizeSha256Digest(opts.expectedSha256);
            if (normExpectedSha.isEmpty()) {
                throw new IOException("Invalid expected SHA-256");
            }
            expectedDigest = PosixFs.hexToBytes(normExpectedSha);
        }

        String tooLargeMsg = (opts != null && opts.tooLargeMessage != null && !opts.tooLargeMessage.isEmpty())
            ? opts.tooLargeMessage
            : I18n.t(S.distro_err_response_too_large, urlStr);
        String accept = (opts != null && opts.accept != null && !opts.accept.isEmpty())
            ? opts.accept : MirrorLogic.ACCEPT_ANY;
        HttpClient.OpenOptions openOpts = new HttpClient.OpenOptions()
            .connectTimeoutMs(connectTimeoutMs)
            .maxRedirectHops(opts != null ? opts.maxRedirectHops : 8)
            .identityEncoding(opts != null && opts.identityEncoding)
            .requirePublicDns(opts != null && opts.requirePublicDns)
            .hopValidator(hopValidator);

        boolean ok = false;
        HttpURLConnection conn = null;
        try {
            PosixFs.removeIfFileOrSymlink(dest);
            conn = HttpClient.openFollowingRedirects(
                app, urlStr, proxy, accept, null, null, openOpts, cancel);

            long contentLen = conn.getContentLengthLong();
            if (maxBytes > 0L && contentLen > maxBytes) {
                throw new IOException(tooLargeMsg);
            }
            if (expectedSize > 0L && contentLen > 0L && contentLen != expectedSize) {
                String msg = (opts != null && opts.sizeMismatchMessage != null && !opts.sizeMismatchMessage.isEmpty())
                    ? opts.sizeMismatchMessage
                    : ("Size mismatch (expected " + expectedSize + ", got " + contentLen + ")");
                throw new IOException(msg);
            }

            final MessageDigest md;
            try {
                md = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }

            long denom = contentLen > 0L ? contentLen : expectedSize;
            long done = 0L;
            long lastCb = 0L;
            HttpClient.DlProgress progress = opts != null ? opts.progress : null;
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                 FileOutputStream fos = PosixFs.openExclusiveNoFollow(dest, mode);
                 BufferedOutputStream out = new BufferedOutputStream(fos, 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancel != null) cancel.check();
                    done += n;
                    if (maxBytes > 0L && done > maxBytes) {
                        throw new IOException(tooLargeMsg);
                    }
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                    if (progress != null && (done - lastCb >= step || (denom > 0L && done == denom))) {
                        lastCb = done;
                        progress.onBytes(done, denom);
                    }
                }
                if (cancel != null) cancel.check();
                out.flush();
                fos.getFD().sync();
            }

            if (cancel != null) cancel.conn.compareAndSet(conn, null);
            conn.disconnect();
            conn = null;

            boolean allowEmpty = opts != null && opts.allowEmpty;
            if (!allowEmpty && done <= 0L) {
                throw new IOException(I18n.t(S.distro_err_file_empty));
            }
            if (expectedSize > 0L && done != expectedSize) {
                String msg = (opts != null && opts.sizeMismatchMessage != null && !opts.sizeMismatchMessage.isEmpty())
                    ? opts.sizeMismatchMessage
                    : ("Download size mismatch (expected " + expectedSize + ", got " + done + ")");
                throw new IOException(msg);
            }
            if (progress != null && (done != lastCb || denom <= 0L)) {
                progress.onBytes(done, denom > 0L ? denom : done);
            }

            byte[] actualDigest = md.digest();
            String actualSha = PosixFs.hexLower(actualDigest);
            if (expectedDigest != null && !MessageDigest.isEqual(expectedDigest, actualDigest)) {
                String shaMsg = (opts != null && opts.sha256MismatchMessage != null && !opts.sha256MismatchMessage.isEmpty())
                    ? opts.sha256MismatchMessage : "SHA-256 verification failed";
                throw new DigestMismatchException(shaMsg, normExpectedSha, actualSha);
            }

            if (opts != null && opts.fileValidator != null) {
                opts.fileValidator.validate(dest);
            }

            ok = true;
            return new DownloadResult(done, actualSha);
        } catch (IOException e) {
            if (cancel != null && cancel.isCancelled()) {
                throw new HttpClient.CancelledException();
            }
            throw e;
        } finally {
            if (conn != null) {
                if (cancel != null) cancel.conn.compareAndSet(conn, null);
                conn.disconnect();
            }
            if (!ok) {
                PosixFs.removeIfFileOrSymlink(dest);
            }
        }
    }
}
