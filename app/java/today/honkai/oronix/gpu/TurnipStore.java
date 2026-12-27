package today.honkai.oronix.gpu;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.json.JSONObject;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;

/**
 * Host Turnip (Android Bionic) atomic storage, ELF/ZIP validation, crash circuit breaker,
 * and ground-truth Guest Turnip Nix GC-root probing.
 */
public final class TurnipStore {
    private static final String HOST_TURNIP_ACTIVE_FILE = "active-host-turnip.txt";
    private static final String HOST_META_KEY = PrefsStore.KEY_TURNIP_META_PREFIX + "host";
    private static final String HOST_TURNIP_VERIFIED_KEY = "host_turnip_verified_sha";
    private static final String HOST_SYSVK_VERIFIED_FP_KEY = "host_sysvk_verified_fp";
    /* Lock invariant: HOST_TURNIP_LOCK lives on TurnipStore and is NEVER nested inside SharedNixStore.NIX_LOCK. */
    private static final Object HOST_TURNIP_LOCK = new Object();
    private static long hostTurnipGeneration;
    /* Serializes SysVk probe/load breaker transitions (WaylandServer.class -> HOST_SYSVK_LOCK). */
    public static final Object HOST_SYSVK_LOCK = new Object();
    private static volatile boolean sysVkOpInFlight;

    private static final class FileShaMemo {
        final String path;
        final long len;
        final long mtime;
        final String sha;

        FileShaMemo(String path, long len, long mtime, String sha) {
            this.path = path;
            this.len = len;
            this.mtime = mtime;
            this.sha = sha;
        }
    }

    private static volatile FileShaMemo cachedHostSha;

    private static String memoizedHostSha256(File f) {
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return "";
        String path = f.getPath();
        long len = f.length();
        long mtime = f.lastModified();
        FileShaMemo memo = cachedHostSha;
        if (memo != null && len == memo.len && mtime == memo.mtime && path.equals(memo.path)) {
            return memo.sha;
        }
        String sha = PosixFs.fileSha256(f);
        if (!sha.isEmpty()) {
            cachedHostSha = new FileShaMemo(path, len, mtime, sha);
        }
        return sha;
    }

    public static final class InstalledHostInfo {
        public final String family;
        public final String variant;
        public final String tag;
        public final String fileName;
        public final String repo;
        public final String channel;
        public final String packId;
        public final String version;
        public final String sha256;
        public final String assetSha256;
        public final int minApi;
        public final boolean needsLibHardware;
        public final String source;
        final String asset;
        final String label;

        InstalledHostInfo(String family, String variant, String tag, String fileName, String repo,
                          String channel, String packId, String version, String sha256, String assetSha256,
                          int minApi, boolean needsLibHardware, String source,
                          String asset, String label) {
            this.family = family != null ? family.trim().toLowerCase(Locale.US) : "";
            this.variant = variant != null ? variant.trim() : "";
            this.tag = tag != null ? tag.trim() : "";
            this.fileName = fileName != null ? fileName.trim() : "";
            this.repo = repo != null ? repo.trim() : "";
            this.channel = channel != null ? channel.trim() : "";
            this.packId = packId != null ? packId.trim() : "";
            this.version = (version != null && !version.trim().isEmpty()) ? version.trim() : this.tag;
            this.sha256 = sha256 != null ? sha256.trim().toLowerCase(Locale.US) : "";
            this.assetSha256 = assetSha256 != null ? assetSha256.trim().toLowerCase(Locale.US) : "";
            this.minApi = Math.max(0, minApi);
            this.needsLibHardware = needsLibHardware;
            this.source = "catalog".equalsIgnoreCase(source) ? "catalog" : "local";
            this.asset = asset != null ? asset : "";
            this.label = label != null ? label : "";
        }

        public boolean hasVariant() {
            return !family.isEmpty() && !variant.isEmpty();
        }

        public boolean isCustomLocal() {
            return "local".equals(source) || channel.isEmpty();
        }

        public GpuCatalogLogic.InstalledDriverState toDriverState() {
            return new GpuCatalogLogic.InstalledDriverState(true, channel, version, assetSha256, isCustomLocal());
        }

        String summaryName() {
            String ver = !version.isEmpty() ? version : tag;
            if (!ver.isEmpty()) return variant.isEmpty() ? ver : (ver + " \u00b7 " + variant);
            return label;
        }

        public String displayName(GpuCatalogLogic.CatalogV2 catalog) {
            if (!channel.isEmpty()) {
                String chLbl = GpuCatalogLogic.channelDisplayName(catalog, channel);
                String ver = !version.isEmpty() ? version : tag;
                return !ver.isEmpty() ? (chLbl + " \u00b7 " + ver) : chLbl;
            }
            String ver = !version.isEmpty() ? version : tag;
            if (!ver.isEmpty()) return !variant.isEmpty() ? (variant + " \u00b7 " + ver) : ver;
            if (!variant.isEmpty()) return variant;
            return TurnipLogic.familyShortName(family);
        }
    }

    /** Only an allowed attempt has a durable main-process pending marker. */
    public static final class HostGpuAttempt {
        public final String key;
        public final String path;
        public final String event;

        private HostGpuAttempt(String key, String path, String event) {
            this.key = key;
            this.path = path;
            this.event = event;
        }

        private static HostGpuAttempt skip(String event) {
            return new HostGpuAttempt(null, null, event);
        }

        private static HostGpuAttempt failed(String operation, GpuProbeLogic.Result result) {
            return skip(operation + " failed (" + result.status + ")"
                + (result.tripsBreaker() ? ", circuit breaker tripped" : ""));
        }
    }

    private static final class ImportedHostSo {
        final String metaName;
        final String family;
        final Elf64InspectLogic.Report report;

        ImportedHostSo(String metaName, String family, Elf64InspectLogic.Report report) {
            this.metaName = metaName != null ? metaName : "";
            this.family = (family != null && !family.isEmpty()) ? family : TurnipLogic.FAMILY_TURNIP;
            this.report = report;
        }
    }

    private TurnipStore() {}

    /* ======================== 1. HOST TURNIP STORAGE & CIRCUIT BREAKER ======================== */

    static File hostTurnipDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "turnip-host");
    }

    private static boolean isManagedHostDriverSo(String name) {
        if (name == null || !name.endsWith(".so")) return false;
        return name.startsWith("libvulkan_freedreno") || name.startsWith("libvulkan_panfrost");
    }

    private static long hostPageSize() {
        try {
            long ps = Os.sysconf(OsConstants._SC_PAGESIZE);
            if (ps >= 4096L) return ps;
        } catch (Throwable ignored) {}
        return 4096L;
    }

    public static File hostTurnipFile(Context ctx) {
        File dir = hostTurnipDir(ctx);
        synchronized (HOST_TURNIP_LOCK) {
            String activeName = PosixFs.readTrimmed(new File(dir, HOST_TURNIP_ACTIVE_FILE));
            if (TurnipLogic.isSafeHostDriverFileName(activeName)) {
                File active = new File(dir, activeName);
                if (active.isFile() && !PosixFs.isSymlink(active)) return active;
            }
            String[] legacyNames = { "libvulkan_freedreno.so", "libvulkan_panfrost.so" };
            for (String legacyName : legacyNames) {
                File legacy = new File(dir, legacyName);
                if (legacy.isFile() && !PosixFs.isSymlink(legacy)) {
                    String sha = PosixFs.fileSha256(legacy);
                    String fam = TurnipLogic.inferFamilyFromFileName(legacyName);
                    String hashedName = TurnipLogic.hostDriverFileName(fam, sha);
                    if (!hashedName.equals(legacyName)) {
                        File hashed = new File(dir, hashedName);
                        try {
                            if (hashed.isFile() && !PosixFs.isSymlink(hashed) && sha.equals(PosixFs.fileSha256(hashed))) {
                                legacy.delete();
                            } else {
                                Os.rename(legacy.getPath(), hashed.getPath());
                            }
                            PosixFs.writePrivateBytesAtomic(new File(dir, HOST_TURNIP_ACTIVE_FILE),
                                (hashedName + "\n").getBytes(StandardCharsets.UTF_8), 0600);
                            return hashed;
                        } catch (Throwable ignored) {}
                    }
                    return legacy;
                }
            }
            return new File(dir, "libvulkan_freedreno.so");
        }
    }

    public static String activeHostDriverFamily(Context ctx) {
        InstalledHostInfo info = readInstalledHostDriver(ctx);
        return info != null ? info.family : "";
    }

    /**
     * Reads installed Host GPU driver family/variant/tag metadata from disk + prefs.
     * Returns {@code null} when no host driver file exists; for custom local imports or
     * unindexed files, {@link InstalledHostInfo#variant} is empty.
     */
    public static InstalledHostInfo readInstalledHostDriver(Context ctx) {
        if (ctx == null) return null;
        return readInstalledHostDriverForFile(ctx, hostTurnipFile(ctx));
    }

    private static InstalledHostInfo readInstalledHostDriverForFile(Context ctx, File f) {
        if (ctx == null || f == null || !f.isFile() || PosixFs.isSymlink(f)) return null;
        String sha = memoizedHostSha256(f);
        String fileName = f.getName();
        if (!sha.isEmpty()) {
            String raw = PrefsStore.prefs(ctx).getString(HOST_META_KEY, "");
            if (!raw.isEmpty()) {
                try {
                    JSONObject o = new JSONObject(raw);
                    if (sha.equals(o.optString("sha", ""))) {
                        String repo = o.optString("repo", "");
                        String tag = o.optString("tag", "");
                        String asset = o.optString("asset", "");
                        String variant = o.optString("variant", "");
                        String label = o.optString("label", "");
                        String fam = o.optString("family", "").trim();
                        if (fam.isEmpty()) {
                            fam = TurnipLogic.inferFamilyFromFileName(asset + " " + variant + " " + repo + " " + label);
                        }
                        String channel = o.optString("channel", "");
                        String packId = o.optString("packId", "");
                        String version = o.optString("version", tag);
                        String assetSha256 = o.optString("assetSha256", "");
                        int minApi = o.optInt("minApi", 0);
                        boolean needsLibHardware = o.optBoolean("needsLibHardware", false);
                        String source = o.optString("source", (!channel.isEmpty() || !repo.isEmpty()) ? "catalog" : "local");
                        return new InstalledHostInfo(fam, variant, tag, fileName, repo,
                            channel, packId, version, sha, assetSha256, minApi, needsLibHardware, source, asset, label);
                    }
                } catch (Throwable ignored) {}
            }
        }
        return new InstalledHostInfo(TurnipLogic.inferFamilyFromFileName(fileName),
            "", "", fileName, "", "", "", "", sha, "", 0, false, "local", "", "");
    }

    /**
     * Reads installed Host driver metadata only when Host GPU mode uses the custom host .so
     * ({@code auto} or {@code custom}); returns {@code null} in {@code off} or {@code system} mode.
     */
    public static InstalledHostInfo readActiveHostDriver(Context ctx) {
        if (ctx == null) return null;
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (!GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
                && !GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode)) {
            return null;
        }
        return readInstalledHostDriver(ctx);
    }

    private static File commitHostTurnipStaged(Context app, File stage, String family) throws IOException {
        File dir = hostTurnipDir(app);
        String sha = PosixFs.fileSha256(stage);
        if (sha.isEmpty()) throw new IOException(I18n.t(S.distro_err_write_driver, "sha256 failed"));
        String hashedName = TurnipLogic.hostDriverFileName(family, sha);
        File dst = new File(dir, hashedName);
        synchronized (HOST_TURNIP_LOCK) {
            try { Os.rename(stage.getPath(), dst.getPath()); }
            catch (ErrnoException e) { throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e); }
            PosixFs.writePrivateBytesAtomic(new File(dir, HOST_TURNIP_ACTIVE_FILE),
                (hashedName + "\n").getBytes(StandardCharsets.UTF_8), 0600);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && !hashedName.equals(f.getName()) && isManagedHostDriverSo(f.getName())) {
                        f.delete();
                    }
                }
            }
            hostTurnipGeneration++;
            cachedHostSha = new FileShaMemo(dst.getPath(), dst.length(), dst.lastModified(), sha);
            return dst;
        }
    }

    private static String formatHostSummary(long bytes, String sha) {
        return InstanceStore.formatBytes(bytes) + (sha.length() >= 8 ? (" · SHA-256 " + sha.substring(0, 8)) : "");
    }

    static String hostTurnipSummary(File f) {
        if (f == null || !f.isFile() || PosixFs.isSymlink(f)) return "";
        return formatHostSummary(f.length(), memoizedHostSha256(f));
    }

    public static String hostTurnipSummaryWithMeta(Context ctx) {
        if (ctx == null) return "";
        File f = hostTurnipFile(ctx);
        InstalledHostInfo info = readInstalledHostDriverForFile(ctx, f);
        if (info == null) return "";
        String base = formatHostSummary(f.length(), info.sha256);
        String name = info.summaryName();
        return name.isEmpty() ? base : (name + " · " + base);
    }

    private static ImportedHostSo importHostTurnipFile(InputStream in, File dst, String nameHint) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException(I18n.t(S.distro_err_create_dir, parent.getPath()));
        }
        File tmp = new File(parent, dst.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
        byte[] head = new byte[Math.min(TurnipLogic.TURNIP_PROBE_BYTES, 256 * 1024)];
        int headLen = 0;
        long total = 0;
        boolean committed = false;
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > GpuCatalogLogic.MAX_PACK_BYTES) throw new IOException(I18n.t(S.distro_err_turnip_too_large));
                    if (headLen < head.length) {
                        int take = Math.min(n, head.length - headLen);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (total == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            Elf64InspectLogic.Report report = Elf64InspectLogic.inspect(tmp);
            validateHostElfReport(report);
            String family = inferHostFamilyFromReport(report, head, headLen, nameHint);
            try { Os.chmod(tmp.getPath(), 0444); } catch (Throwable ignored) {}
            try { Os.rename(tmp.getPath(), dst.getPath()); }
            catch (ErrnoException e) { throw new IOException(I18n.t(S.distro_err_write_driver, e.getMessage()), e); }
            committed = true;
            return new ImportedHostSo("", family, report);
        } finally {
            if (!committed) tmp.delete();
        }
    }

    private static void validateHostElfReport(Elf64InspectLogic.Report report) throws IOException {
        if (report != null && report.validElf64 && report.abiKind == Elf64InspectLogic.AbiKind.GUEST_GLIBC) {
            throw new GuestGpuStore.WrongAbiException(
                Elf64InspectLogic.AbiKind.GUEST_GLIBC, report,
                I18n.t(S.turnip_elf_host_got_linux));
        }
        Elf64InspectLogic.ValidationResult vr =
            Elf64InspectLogic.validateStrictHost(report, Build.VERSION.SDK_INT);
        if (!vr.ok) {
            throw new IOException(vr.summary());
        }
        long pageSize = hostPageSize();
        if (pageSize > Elf64InspectLogic.MIN_PT_LOAD_ALIGN) {
            for (Elf64InspectLogic.PtLoadSegment seg : report.ptLoads) {
                if (!seg.isAligned(pageSize)) {
                    throw new IOException(I18n.t(S.turnip_elf_page_align, seg.align / 1024L, pageSize / 1024L));
                }
            }
        }
    }

    private static String inferHostFamilyFromReport(Elf64InspectLogic.Report report,
                                                    byte[] head, int headLen, String nameHint) {
        String combined = (report != null ? report.soname : "") + " " + (nameHint != null ? nameHint : "");
        String low = combined.toLowerCase(Locale.US);
        if (low.contains("panfrost") || low.contains("panvk")) return TurnipLogic.FAMILY_PANVK;
        if (low.contains("freedreno") || low.contains("turnip")) return TurnipLogic.FAMILY_TURNIP;
        return TurnipLogic.inferFamilyFromElf(head, headLen, nameHint);
    }

    private static ImportedHostSo extractHostTurnipZip(File zipFile, File dst) throws IOException {
        GuestGpuStore.validateZipContainment(zipFile, 128, GpuCatalogLogic.MAX_PACK_BYTES);
        try (ZipFile zf = new ZipFile(zipFile)) {
            List<String> names = new ArrayList<>();
            ZipEntry metaEntry = null;
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                names.add(e.getName());
                if (!e.isDirectory() && metaEntry == null
                        && "meta.json".equalsIgnoreCase(MirrorLogic.baseName(e.getName().replace('\\', '/')))) {
                    metaEntry = e;
                }
            }
            String metaLib = "", metaName = "";
            if (metaEntry != null) {
                try (InputStream in = zf.getInputStream(metaEntry)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0 && bos.size() + n <= 64 * 1024) bos.write(buf, 0, n);
                    if (bos.size() > 0) {
                        JSONObject o = new JSONObject(bos.toString(StandardCharsets.UTF_8.name()));
                        metaLib = o.optString("libraryName", "").trim();
                        metaName = o.optString("name", "").trim();
                    }
                } catch (Throwable ignored) {}
            }
            String chosen = TurnipLogic.chooseTurnipZipEntry(names, metaLib);
            ZipEntry soEntry = chosen != null ? zf.getEntry(chosen) : null;
            if (soEntry == null || soEntry.isDirectory()) throw new IOException(I18n.t(S.distro_err_zip_no_so));
            ImportedHostSo imported;
            try (InputStream in = zf.getInputStream(soEntry)) {
                imported = importHostTurnipFile(in, dst, metaLib + " " + chosen);
            }
            return new ImportedHostSo(metaName, imported.family, imported.report);
        } catch (ZipException e) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), e);
        }
    }

    /**
     * Installs an Oronix Driver Spec v1 {@code host} or {@code unified} ZIP into atomic Host
     * Vulkan storage, validating ZIP containment, {@code oronix-driver.json}, Host {@code .so}
     * SHA-256, and strict {@link Elf64InspectLogic#validateStrictHost} against {@link Build.VERSION#SDK_INT}.
     */
    public static InstalledHostInfo installHostFromSpecV1Zip(Context ctx,
                                                             File zipFile,
                                                             GpuCatalogLogic.ReleaseEntry releaseOrNull)
            throws IOException {
        if (ctx == null) throw new IOException(I18n.t(S.turnip_op_failed));
        if (zipFile == null || !zipFile.isFile() || PosixFs.isSymlink(zipFile)) {
            throw new IOException(I18n.t(S.distro_err_open_file));
        }
        Context app = ctx.getApplicationContext();
        GuestGpuStore.validateZipContainment(zipFile, GpuCatalogLogic.MAX_PACK_ENTRIES, GpuCatalogLogic.MAX_PACK_BYTES);

        File stage = prepareHostStage(app);
        boolean committed = false;
        try {
            final GpuCatalogLogic.PackManifest manifest;
            final String extractedSoSha;
            try (ZipFile zf = new ZipFile(zipFile)) {
                long[] remaining = { GpuCatalogLogic.MAX_PACK_BYTES };
                ZipEntry manEntry = zf.getEntry("oronix-driver.json");
                if (manEntry == null || manEntry.isDirectory()) {
                    throw new IOException("Spec v1 pack missing oronix-driver.json");
                }
                String manJson = new String(
                    GuestGpuStore.readZipEntryBounded(zf, manEntry, 256 * 1024, remaining),
                    StandardCharsets.UTF_8);
                try {
                    manifest = GpuCatalogLogic.parsePackManifest(manJson);
                } catch (IllegalArgumentException iae) {
                    throw new IOException("Invalid oronix-driver.json: " + iae.getMessage(), iae);
                }
                if (GpuCatalogLogic.TARGET_GUEST.equals(manifest.target)) {
                    throw new GuestGpuStore.WrongAbiException(
                        Elf64InspectLogic.AbiKind.GUEST_GLIBC,
                        I18n.t(S.turnip_elf_host_got_linux));
                }
                if ((!GpuCatalogLogic.TARGET_HOST.equals(manifest.target)
                        && !GpuCatalogLogic.TARGET_UNIFIED.equals(manifest.target))
                        || manifest.host == null) {
                    throw new IOException("Spec v1 pack missing host section (target=" + manifest.target + ")");
                }
                if (manifest.host.minApi > Build.VERSION.SDK_INT) {
                    throw new IOException("Host driver requires Android API " + manifest.host.minApi
                        + " (device is API " + Build.VERSION.SDK_INT + ")");
                }
                ZipEntry soEntry = zf.getEntry(manifest.host.libraryPath);
                if (soEntry == null || soEntry.isDirectory()) {
                    throw new IOException("Spec v1 pack missing host library: " + manifest.host.libraryPath);
                }
                extractedSoSha = GuestGpuStore.extractZipEntryToFileWithSha256(zf, soEntry, stage, remaining);
                if (!PosixFs.constantTimeEqualsAscii(manifest.host.sha256, extractedSoSha)) {
                    throw new IOException("Host driver .so SHA-256 mismatch against oronix-driver.json");
                }
            } catch (ZipException ze) {
                throw new IOException(I18n.t(S.distro_err_zip_invalid), ze);
            }

            Elf64InspectLogic.Report report = Elf64InspectLogic.inspect(stage);
            validateHostElfReport(report);
            try { Os.chmod(stage.getPath(), 0444); } catch (Throwable ignored) {}

            File finalDst = commitHostTurnipStaged(app, stage, manifest.family);
            committed = true;

            String version = (releaseOrNull != null && !releaseOrNull.tag.isEmpty())
                ? releaseOrNull.tag : manifest.version;
            String variantSlug = deriveVariantFromChannel(manifest.channel);
            String repo = manifest.upstream != null ? manifest.upstream.repo : "";
            String assetName = zipFile.getName();
            String assetSha = "";
            if (releaseOrNull != null) {
                GpuCatalogLogic.ReleaseAsset ra = releaseOrNull.assetForTarget(GpuCatalogLogic.TARGET_HOST);
                if (ra != null) {
                    if (!ra.name.isEmpty()) assetName = ra.name;
                    if (GpuCatalogLogic.isValidSha256Hex(ra.sha256)) assetSha = ra.sha256;
                }
            }
            int effMinApi = Math.max(manifest.host.minApi, report.derivedMinApi);
            boolean effNeedsHw = manifest.host.needsLibHardware || report.needsLibHardware;
            String source = releaseOrNull != null ? "catalog" : "local";

            InstalledHostInfo meta = new InstalledHostInfo(
                manifest.family, variantSlug, version, finalDst.getName(), repo,
                manifest.channel, manifest.id, version, extractedSoSha, assetSha,
                effMinApi, effNeedsHw, source, assetName, manifest.id);
            finalizeHostInstall(app, finalDst, meta);
            WaylandServer.clearCachedGpuFlags();
            return readInstalledHostDriver(app);
        } finally {
            if (!committed) stage.delete();
        }
    }

    private static String deriveVariantFromChannel(String channel) {
        if (channel == null || channel.isEmpty()) return "";
        int slash = channel.indexOf('/');
        return (slash >= 0 && slash + 1 < channel.length()) ? channel.substring(slash + 1) : channel;
    }

    private static File prepareHostStage(Context app) throws IOException {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, InstanceProvisioner.deviceAbi()));
        }
        File dir = hostTurnipDir(app);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t(S.distro_err_create_dir, dir.getPath()));
        return new File(dir, "libvulkan_driver.stage." + PosixFs.TMP_SEQ.incrementAndGet() + ".tmp");
    }

    private static void finalizeHostInstall(Context app, File dst, InstalledHostInfo meta) {
        String sha = PosixFs.fileSha256(dst);
        String fam = (meta != null && !meta.family.isEmpty())
            ? meta.family : TurnipLogic.inferFamilyFromFileName(dst != null ? dst.getName() : "");
        SharedPreferences.Editor ed = PrefsStore.prefs(app).edit();
        if (meta != null && !sha.isEmpty()) {
            try {
                JSONObject o = new JSONObject()
                    .put("family", fam)
                    .put("repo", meta.repo)
                    .put("tag", meta.tag)
                    .put("asset", meta.asset)
                    .put("variant", meta.variant)
                    .put("label", meta.label)
                    .put("sha", sha)
                    .put("channel", meta.channel)
                    .put("packId", meta.packId)
                    .put("version", meta.version)
                    .put("assetSha256", meta.assetSha256)
                    .put("minApi", meta.minApi)
                    .put("needsLibHardware", meta.needsLibHardware)
                    .put("source", meta.source);
                ed.putString(HOST_META_KEY, o.toString());
            } catch (Throwable ignored) {}
        } else {
            ed.remove(HOST_META_KEY);
        }
        ed.remove(PrefsStore.KEY_HOST_TURNIP_PENDING)
            .remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED)
            .remove(PrefsStore.KEY_HOST_TURNIP_ERR)
            .commit();
        String src = (meta != null && !meta.source.isEmpty()) ? meta.source : "local";
        StringBuilder sb = new StringBuilder("Installed Host GPU driver: ").append(fam);
        sb.append(" (source=").append(src);
        if (meta != null && !meta.channel.isEmpty()) sb.append(", channel=").append(meta.channel);
        if (meta != null && "catalog".equals(src) && !meta.version.isEmpty()) {
            sb.append(", version=").append(meta.version);
        }
        if (sha != null && sha.length() >= 8) sb.append(", sha=").append(sha.substring(0, 8));
        sb.append(')');
        AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", sb.toString());
    }

    /** Imports a local Host Vulkan .so or .zip archive (Spec v1, AdrenoTools, or raw .so). */
    public static void importHostTurnipStream(Context ctx, InputStream in, String fallbackLabel) throws IOException {
        if (in == null) throw new IOException(I18n.t(S.distro_err_open_file));
        Context app = ctx.getApplicationContext();
        File stage = prepareHostStage(app);
        boolean committed = false;
        try {
            PushbackInputStream pb = new PushbackInputStream(in, 4);
            byte[] magic = new byte[4];
            int got = 0;
            while (got < 4) { int r = pb.read(magic, got, 4 - got); if (r <= 0) break; got += r; }
            if (got == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
            pb.unread(magic, 0, got);
            String label = fallbackLabel != null ? fallbackLabel.trim() : "";
            String family;
            Elf64InspectLogic.Report elfReport;
            if (MirrorLogic.isZipHeader(magic, got)) {
                File tmpZip = new File(stage.getParentFile(), stage.getName() + "." + PosixFs.TMP_SEQ.incrementAndGet() + ".zip.tmp");
                try {
                    try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpZip), 65536)) {
                        byte[] buf = new byte[65536];
                        long total = 0;
                        int n;
                        while ((n = pb.read(buf)) > 0) {
                            total += n;
                            if (total > GpuCatalogLogic.MAX_PACK_BYTES) throw new IOException(I18n.t(S.distro_err_zip_too_large));
                            out.write(buf, 0, n);
                        }
                    }
                    if (GuestGpuStore.zipHasSpecV1Manifest(tmpZip)) {
                        installHostFromSpecV1Zip(app, tmpZip, null);
                        return;
                    }
                    ImportedHostSo ext = extractHostTurnipZip(tmpZip, stage);
                    if (!ext.metaName.isEmpty()) label = ext.metaName;
                    family = ext.family;
                    elfReport = ext.report;
                } finally {
                    tmpZip.delete();
                }
            } else {
                ImportedHostSo imp = importHostTurnipFile(pb, stage, label);
                family = imp.family;
                elfReport = imp.report;
            }
            File finalDst = commitHostTurnipStaged(app, stage, family);
            committed = true;
            int minApi = elfReport != null ? elfReport.derivedMinApi : 0;
            boolean needsHw = elfReport != null && elfReport.needsLibHardware;
            InstalledHostInfo baseMeta = new InstalledHostInfo(
                family, "", "", finalDst.getName(), "",
                "", "", "", "", "",
                minApi, needsHw, "local", "", label);
            finalizeHostInstall(app, finalDst, baseMeta);
            WaylandServer.clearCachedGpuFlags();
        } finally {
            if (!committed) stage.delete();
        }
    }

    static void removeHostTurnip(Context ctx) {
        Context app = ctx.getApplicationContext();
        File dir = hostTurnipDir(app);
        boolean hadDriver = false;
        synchronized (HOST_TURNIP_LOCK) {
            if (new File(dir, HOST_TURNIP_ACTIVE_FILE).delete()) hadDriver = true;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f != null && isManagedHostDriverSo(f.getName())) {
                        if (f.delete()) hadDriver = true;
                    }
                }
            }
            cachedHostSha = null;
            if (PrefsStore.prefs(app).contains(HOST_META_KEY)) hadDriver = true;
            PrefsStore.prefs(app).edit().remove(HOST_META_KEY).apply();
            resetHostTurnipBreaker(app);
        }
        WaylandServer.clearCachedGpuFlags();
        if (hadDriver) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", "Removed Host GPU driver");
        }
    }

    static void resetHostTurnipBreaker(Context ctx) {
        synchronized (HOST_TURNIP_LOCK) {
            hostTurnipGeneration++;
            PrefsStore.prefs(ctx).edit()
                .remove(HOST_TURNIP_VERIFIED_KEY)
                .remove(PrefsStore.KEY_HOST_TURNIP_PENDING)
                .remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED)
                .remove(PrefsStore.KEY_HOST_TURNIP_ERR)
                .commit();
        }
    }

    private static boolean isHostTurnipVerified(Context ctx, String sha) {
        return GpuProbeLogic.isPreflightCached(sha, PrefsStore.prefs(ctx).getString(HOST_TURNIP_VERIFIED_KEY, ""));
    }

    private static void markHostTurnipVerified(Context ctx, String sha) {
        PrefsStore.prefs(ctx).edit().putString(HOST_TURNIP_VERIFIED_KEY, sha).apply();
    }

    public static String hostTurnipBlockedError(Context ctx) {
        File f = hostTurnipFile(ctx);
        if (!f.isFile() || PosixFs.isSymlink(f)) return "";
        String sha = memoizedHostSha256(f);
        if (sha.isEmpty()) return "";
        SharedPreferences sp = PrefsStore.prefs(ctx);
        if (sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, ""))) {
            String raw = sp.getString(PrefsStore.KEY_HOST_TURNIP_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        return sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_PENDING, "")) ? I18n.t(S.distro_turnip_blocked_crash) : "";
    }

    public static HostGpuAttempt prepareHostTurnipLoad(Context ctx) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        File file;
        String sha;
        long generation;
        synchronized (HOST_TURNIP_LOCK) {
            file = hostTurnipFile(ctx);
            sha = PosixFs.fileSha256(file);
            if (sha.isEmpty()) {
                if (sp.contains(PrefsStore.KEY_HOST_TURNIP_PENDING)) {
                    sp.edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING).commit();
                }
                return HostGpuAttempt.skip(null);
            }
            if (sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_PENDING, ""))) {
                finishHostTurnipLoad(ctx, sha, false, "__CRASH__");
                return HostGpuAttempt.skip("Imported host GPU driver crashed on last load, circuit breaker tripped");
            }
            if (sha.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, ""))) {
                return HostGpuAttempt.skip(null);
            }
            if (isHostTurnipVerified(ctx, sha)) return beginHostTurnipLoad(sp, file, sha);
            generation = hostTurnipGeneration;
        }

        // Keep host file queries responsive. Discard replies after install, removal or manual reset.
        GpuProbeLogic.Result result = GpuProbeClient.preflightCustomIcd(ctx, file.getAbsolutePath());
        synchronized (HOST_TURNIP_LOCK) {
            if (generation != hostTurnipGeneration || !sha.equals(PosixFs.fileSha256(file))) {
                return HostGpuAttempt.skip("Host GPU driver changed during preflight");
            }
            if (!result.ok()) {
                if (result.tripsBreaker()) finishHostTurnipLoad(ctx, sha, false, result.error);
                return HostGpuAttempt.failed("Host GPU preflight", result);
            }
            markHostTurnipVerified(ctx, sha);
            return beginHostTurnipLoad(sp, file, sha);
        }
    }

    private static HostGpuAttempt beginHostTurnipLoad(SharedPreferences sp, File file, String sha) {
        if (!sp.edit().putString(PrefsStore.KEY_HOST_TURNIP_PENDING, sha).commit()) {
            sp.edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING).apply();
            return HostGpuAttempt.skip("Could not persist host GPU load marker");
        }
        return new HostGpuAttempt(sha, file.getAbsolutePath(), null);
    }

    public static void finishHostTurnipLoad(Context ctx, String sha, boolean loaded, String err) {
        if (sha == null || sha.isEmpty()) return;
        SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING);
        if (loaded) {
            ed.remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED).remove(PrefsStore.KEY_HOST_TURNIP_ERR);
        } else {
            String msg = GpuProbeLogic.loadError(err);
            ed.remove(HOST_TURNIP_VERIFIED_KEY)
                .putString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, sha).putString(PrefsStore.KEY_HOST_TURNIP_ERR, msg);
        }
        ed.commit();
    }

    /* ======================== 1b. SYSTEM VULKAN CIRCUIT BREAKER & ELIGIBILITY ======================== */

    private static String sysVkBuildPrefix() {
        String fp = Build.FINGERPRINT != null ? Build.FINGERPRINT.trim() : "unknown";
        return (fp.isEmpty() ? "unknown" : fp) + "|";
    }

    public static String extractProbeDriverVer(String probeSummary) {
        if (probeSummary == null || probeSummary.isEmpty()) return "unknown";
        for (String tok : probeSummary.trim().split("\\s+")) {
            if (tok.startsWith("drv=") && tok.length() > 4) {
                return tok.substring(4);
            }
        }
        return "unknown";
    }

    public static String sysVkFingerprint(String probeSummary) {
        return sysVkBuildPrefix() + extractProbeDriverVer(probeSummary);
    }

    public static void resetHostSysVkBreaker(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            sysVkOpInFlight = false;
            PrefsStore.prefs(ctx).edit()
                .remove(HOST_SYSVK_VERIFIED_FP_KEY)
                .remove(PrefsStore.KEY_HOST_SYSVK_PENDING)
                .remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP)
                .remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR)
                .commit();
        }
    }

    public static String hostSysVkBlockedError(Context ctx) {
        if (ctx == null) return "";
        SharedPreferences sp = PrefsStore.prefs(ctx);
        String prefix = sysVkBuildPrefix();
        String blockedFp = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
        if (!blockedFp.isEmpty() && blockedFp.startsWith(prefix)) {
            String raw = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        if (!sysVkOpInFlight) {
            String pending = sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, "");
            if (!pending.isEmpty() && pending.startsWith(prefix)) {
                return I18n.t(S.distro_turnip_blocked_crash);
            }
        }
        return "";
    }

    private static boolean isHostSysVkVerified(Context ctx, String fp) {
        return GpuProbeLogic.isPreflightCached(fp, PrefsStore.prefs(ctx).getString(HOST_SYSVK_VERIFIED_FP_KEY, ""));
    }

    private static void markHostSysVkVerified(Context ctx, String fp) {
        PrefsStore.prefs(ctx).edit().putString(HOST_SYSVK_VERIFIED_FP_KEY, fp).apply();
    }

    /** Called under HOST_SYSVK_LOCK. No main-process marker is written for remote work. */
    private static GpuProbeLogic.Result probeSysVkLocked(Context ctx) {
        GpuProbeLogic.Result result = GpuProbeClient.probeSystemVulkan(ctx);
        if (result.tripsBreaker()) finishHostSysVkLoad(ctx, sysVkBuildPrefix() + "probe", false, result.error);
        return result;
    }

    public static String probeSystemVulkanGuarded(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            boolean blocked = !hostSysVkBlockedError(ctx).isEmpty();
            return GpuProbeLogic.formatDiagnosticSummary(blocked, () -> probeSysVkLocked(ctx));
        }
    }

    /** Caller holds HOST_SYSVK_LOCK through the subsequent native load and finish. */
    public static HostGpuAttempt prepareHostSysVkLoad(Context ctx) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        String prefix = sysVkBuildPrefix();
        String pending = sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, "");
        if (pending.startsWith(prefix)) {
            finishHostSysVkLoad(ctx, pending, false, "__CRASH__");
            return HostGpuAttempt.skip("System Vulkan crashed on last load, circuit breaker tripped");
        }
        String blocked = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
        if ((prefix + "probe").equals(blocked)) return HostGpuAttempt.skip(null);

        GpuProbeLogic.Result probe = probeSysVkLocked(ctx);
        if (!probe.ok()) return HostGpuAttempt.failed("System Vulkan probe", probe);
        // A failed load blocks that driver version. A new version on the same build can preflight.
        String fp = sysVkFingerprint(probe.summary);
        if (fp.equals(blocked)) return HostGpuAttempt.skip(null);
        if (!isHostSysVkVerified(ctx, fp)) {
            GpuProbeLogic.Result result = GpuProbeClient.preflightSystemVulkan(ctx);
            if (!result.ok()) {
                if (result.tripsBreaker()) finishHostSysVkLoad(ctx, fp, false, result.error);
                return HostGpuAttempt.failed("System Vulkan preflight", result);
            }
            markHostSysVkVerified(ctx, fp);
        }
        return beginHostSysVkLoad(ctx, fp);
    }

    private static HostGpuAttempt beginHostSysVkLoad(Context ctx, String fp) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        sysVkOpInFlight = true;
        if (!sp.edit().putString(PrefsStore.KEY_HOST_SYSVK_PENDING, fp).commit()) {
            sp.edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING).apply();
            sysVkOpInFlight = false;
            return HostGpuAttempt.skip("Could not persist System Vulkan load marker");
        }
        return new HostGpuAttempt(fp, null, null);
    }

    public static void finishHostSysVkLoad(Context ctx, String fp, boolean loaded, String err) {
        synchronized (HOST_SYSVK_LOCK) {
            SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING);
            if (loaded) {
                ed.remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP).remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR);
            } else {
                String normFp = (fp != null && !fp.isEmpty()) ? fp : (sysVkBuildPrefix() + "unknown");
                String msg = GpuProbeLogic.loadError(err);
                ed.remove(HOST_SYSVK_VERIFIED_FP_KEY)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, normFp)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, msg);
            }
            ed.commit();
            sysVkOpInFlight = false;
        }
    }

    /** Cold-start safe check (no libwlbridge.so load) for Android system Vulkan availability. */
    public static boolean hasSystemVulkanFeature(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getApplicationContext().getPackageManager();
                if (pm != null && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return new File("/system/lib64/libvulkan.so").isFile();
    }

    /** UI-safe check: only supported non-Turnip families (e.g. Mali/PanVK) silently use System Vulkan in "auto". */
    public static boolean isAutoSysVkEligible(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        String cachedGpu = GpuDeviceProbe.cachedGpuRenderer();
        GpuCatalogLogic.DeviceMatchResult match = GpuDeviceProbe.probeMatch(ctx, cachedGpu);
        return match.supported && match.effectiveHostPolicy.autoSysVkEligible;
    }

    /** Background-thread check used in WaylandServer.startInternal(): probes GL_RENDERER first, fail-closed on Adreno/unknown. */
    public static boolean isAutoSysVkEligibleForStart(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        String gpu = "";
        try { gpu = GpuDeviceProbe.probeGpuRenderer(); } catch (Throwable ignored) {}
        GpuCatalogLogic.DeviceMatchResult match = GpuDeviceProbe.probeMatch(ctx, gpu);
        boolean eligible = match.supported && match.effectiveHostPolicy.autoSysVkEligible;
        return eligible && hasSystemVulkanFeature(ctx);
    }

    /** UI-safe check: whether {@code auto} mode should try System Vulkan before an installed custom Host PanVK ICD. */
    public static boolean shouldPreferSysVkBeforeCustomHost(Context ctx, String hostMode) {
        return shouldPreferSysVkBeforeCustomHostInternal(ctx, hostMode, false);
    }

    /** Background-thread check used in WaylandServer.startInternal() (never acquires HOST_SYSVK_LOCK or NIX_LOCK). */
    public static boolean shouldPreferSysVkBeforeCustomHostForStart(Context ctx, String hostMode) {
        return shouldPreferSysVkBeforeCustomHostInternal(ctx, hostMode, true);
    }

    private static boolean shouldPreferSysVkBeforeCustomHostInternal(Context ctx, String hostMode, boolean probeGpu) {
        if (ctx == null || !GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode)) return false;
        InstalledHostInfo info = readInstalledHostDriver(ctx);
        if (info == null) return false;
        /* Fast-path skip before EGL probe when installed custom Host ICD is not PanVK/Mali. */
        if (!TurnipLogic.isPanvkHostDriver(info.family, info.variant, info.fileName)
                && !TurnipLogic.isPanvkHostDriver("", info.label, info.asset)) {
            return false;
        }
        boolean autoSysVkEligible = probeGpu
            ? isAutoSysVkEligibleForStart(ctx)
            : (isAutoSysVkEligible(ctx) && hasSystemVulkanFeature(ctx));
        if (!autoSysVkEligible) return false;
        String gpu = probeGpu ? GpuDeviceProbe.probeGpuRenderer() : GpuDeviceProbe.cachedGpuRenderer();
        GpuCatalogLogic.DeviceMatchResult match = GpuDeviceProbe.probeMatch(ctx, gpu);
        if (match.supported && !match.effectiveHostPolicy.preferSysVkBeforeCustomHost) {
            return false;
        }
        return TurnipLogic.shouldPreferSysVkBeforeCustomHost(hostMode, true, info.family, info.variant, info.fileName)
            || TurnipLogic.shouldPreferSysVkBeforeCustomHost(hostMode, true, "", info.label, info.asset);
    }

    /* ======================== 2. GROUND-TRUTH GUEST DRIVER & GPU PROBING ======================== */

    /**
     * Scans {@code /run/opengl-driver/share/vulkan/icd.d/*.json}, resolving each file's individual
     * symlink target so stock Mesa JSONs inside an Oronix {@code buildEnv} are never misidentified.
     */
    public static TurnipLogic.ResolvedGuestIcd resolveBuiltInGuestIcd(Context ctx, File rootfs) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        if (ctx != null) SharedNixStore.sharedNixDir(ctx);
        File nixDir = new File(rootfs, "nix/var/nix/db").isDirectory() ? null : GuestPathResolver.getSharedNixDir();
        File icdDir = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DEFAULT_VK_ICD_DIR);
        if (icdDir == null || !icdDir.isDirectory()) return null;
        File[] files = icdDir.listFiles();
        if (files == null || files.length == 0) return null;

        File gpuMarker = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DEFAULT_VK_GPU_MARKER);
        if (gpuMarker == null || !gpuMarker.isFile()) {
            gpuMarker = new File(icdDir, TurnipLogic.ORONIX_GPU_MARKER_NAME);
        }
        String gpuMarkerContent = (gpuMarker != null && gpuMarker.isFile() && gpuMarker.length() <= 1024)
            ? PosixFs.readTrimmed(gpuMarker) : "";

        File legacyMarker = GuestPathResolver.resolveGuestPath(rootfs, InstanceProvisioner.DEFAULT_VK_ICD_MARKER);
        boolean hasLegacyMarker = (legacyMarker != null && legacyMarker.exists())
            || new File(icdDir, TurnipLogic.ORONIX_TURNIP_MARKER_NAME).exists();

        List<TurnipLogic.IcdCandidate> candidates = new ArrayList<>();
        for (File f : files) {
            if (f == null) continue;
            String name = f.getName();
            if (name == null || !name.endsWith(".json")) continue;
            String guestPath = InstanceProvisioner.DEFAULT_VK_ICD_DIR + "/" + name;
            String resolvedVirtual = GuestPathResolver.resolveVirtualGuestPath(rootfs, nixDir, guestPath);
            if (resolvedVirtual == null || resolvedVirtual.isEmpty()) continue;
            File resolvedFile = GuestPathResolver.mapGuestPath(rootfs, nixDir, resolvedVirtual);
            if (resolvedFile == null || !resolvedFile.isFile()) continue;
            String json = (resolvedFile.length() > 0 && resolvedFile.length() <= 8192)
                ? PosixFs.readTrimmed(resolvedFile) : "";
            candidates.add(new TurnipLogic.IcdCandidate(name, guestPath, resolvedVirtual, json));
        }
        return TurnipLogic.selectOronixGuestIcd(candidates, gpuMarkerContent, hasLegacyMarker);
    }

    public static boolean hasBuiltInGuestTurnip(Context ctx, File rootfs) {
        return resolveBuiltInGuestIcd(ctx, rootfs) != null;
    }

    /**
     * Reads the shared Global Default Guest GPU driver, preferring the zero-Nix
     * {@code /run/oronix/gpu/current} pack first and falling back read-only to the legacy shared
     * Nix GC root {@link NixCommonLogic#DEFAULT_OPENGL_DRIVER_GCROOT_NAME} (never acquires {@code NIX_LOCK}).
     */
    public static TurnipLogic.InstalledGuestInfo readGlobalDefaultGuestDriver(Context ctx) {
        if (ctx == null) return null;
        GuestGpuStore.InstalledPack curPack = GuestGpuStore.readCurrentPack(ctx);
        if (curPack != null) {
            return curPack.toLegacyGuestInfo(true);
        }
        return readLegacyGlobalDefaultGuestDriver(ctx);
    }

    private static TurnipLogic.InstalledGuestInfo readLegacyGlobalDefaultGuestDriver(Context ctx) {
        if (ctx == null) return null;
        String target = SharedNixStore.readSharedGcRoot(ctx, NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_NAME);
        if (target.isEmpty() || !sharedStorePathExists(ctx, target)) return null;
        return TurnipLogic.parseInstalledGuestTurnipFromStorePath(target);
    }

    /**
     * Reads an instance's own per-instance Guest GPU driver from its {@code opengl-driver} GC root
     * without falling back to the global default or recursing into {@code effectiveGuestGpuMode}.
     */
    public static TurnipLogic.InstalledGuestInfo readPerInstanceGuestDriver(Context ctx, Instance inst) {
        if (ctx == null || inst == null || inst.id == null || inst.id.isEmpty()) return null;
        File gcLink = new File(SharedNixStore.sharedNixDir(ctx),
            "var/nix/gcroots/oronix/" + SharedNixStore.safeNixId(inst.id) + "/opengl-driver");
        String target = PosixFs.readlinkOrNull(gcLink);
        if (target != null && !target.isEmpty()) {
            if (!NixCommonLogic.isValidStorePath(target) || !sharedStorePathExists(ctx, target)) {
                return null;
            }
            return TurnipLogic.parseInstalledGuestTurnipFromStorePath(target);
        }
        String stateTarget = PosixFs.readlinkOrNull(
            new File(inst.rootfsDir(), "root/.local/state/oronix/opengl-driver"));
        if (stateTarget != null && NixCommonLogic.isValidStorePath(stateTarget)) {
            File resolved = GuestPathResolver.resolveGuestPath(inst.rootfsDir(), stateTarget);
            if (resolved == null || !resolved.exists()) return null;
            return TurnipLogic.parseInstalledGuestTurnipFromStorePath(stateTarget);
        }
        return null;
    }

    private static boolean sharedStorePathExists(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        return sub != null && !sub.isEmpty() && new File(SharedNixStore.sharedNixDir(ctx), sub).exists();
    }

    /** Returns true when {@code inst} has a legacy per-instance Nix {@code opengl-driver} GC root pinned. */
    public static boolean hasPerInstanceGuestDriver(Context ctx, Instance inst) {
        return readPerInstanceGuestDriver(ctx, inst) != null;
    }

    public static TurnipLogic.InstalledGuestInfo readInstalledGuestTurnip(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return null;
        String mode = inst.effectiveGuestGpuMode(ctx);
        if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) {
            return null;
        }
        if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) {
            GuestGpuStore.InstalledPack curPack = GuestGpuStore.readCurrentPack(ctx);
            if (curPack != null) {
                if (GuestGpuStore.checkInstanceWsiLibs(ctx, inst).ready) {
                    return curPack.toLegacyGuestInfo(true);
                }
                /* Old instance missing WSI sentinel libs: fall back read-only to legacy Nix if present. */
                TurnipLogic.InstalledGuestInfo legacyG = readLegacyGlobalDefaultGuestDriver(ctx);
                if (legacyG != null) return legacyG.withFromGlobalDefault(true);
                TurnipLogic.ResolvedGuestIcd builtIn = resolveBuiltInGuestIcd(ctx, inst.rootfsDir());
                return builtIn != null
                    ? new TurnipLogic.InstalledGuestInfo(builtIn.family, "", "local", false, false, false) : null;
            }
            TurnipLogic.InstalledGuestInfo g = readLegacyGlobalDefaultGuestDriver(ctx);
            return g != null ? g.withFromGlobalDefault(true) : null;
        }
        /* GUEST_GPU_MODE_PINNED */
        String pid = inst.guestGpuPackId != null ? inst.guestGpuPackId.trim() : "";
        if (GpuCatalogLogic.isValidPackId(pid)) {
            GuestGpuStore.InstalledPack pinned = GuestGpuStore.readPack(ctx, pid);
            if (pinned != null && GuestGpuStore.checkInstanceWsiLibs(ctx, inst).ready) {
                return pinned.toLegacyGuestInfo(false);
            }
        }
        TurnipLogic.InstalledGuestInfo p = readPerInstanceGuestDriver(ctx, inst);
        if (p != null) return p;
        TurnipLogic.ResolvedGuestIcd builtIn = resolveBuiltInGuestIcd(ctx, inst.rootfsDir());
        return builtIn != null
            ? new TurnipLogic.InstalledGuestInfo(builtIn.family, "", "local", false, false, false) : null;
    }

    public static int countInstancesWithGuestTurnip(Context ctx, List<Instance> instances) {
        if (ctx == null || instances == null || instances.isEmpty()) return 0;
        int n = 0;
        for (Instance inst : instances) if (readInstalledGuestTurnip(ctx, inst) != null) n++;
        return n;
    }

    public static String detectInstanceDriverFamily(Context ctx, Instance inst) {
        if (ctx == null || inst == null) return TurnipLogic.FAMILY_TURNIP;
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.inferFamilyFromFileName(custom);
        TurnipLogic.InstalledGuestInfo gi = readInstalledGuestTurnip(ctx, inst);
        if (gi != null && !gi.family.isEmpty()) return gi.family;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            SharedNixStore.sharedNixDir(ctx);
            File panFb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_PANVK_ICD);
            if (panFb != null && panFb.isFile()) return TurnipLogic.FAMILY_PANVK;
        }
        String hostFam = activeHostDriverFamily(ctx);
        return !hostFam.isEmpty() ? hostFam : TurnipLogic.FAMILY_TURNIP;
    }

    public static String detectGlobalDriverFamily(Context ctx, List<Instance> instances) {
        if (ctx == null) return TurnipLogic.FAMILY_TURNIP;
        TurnipLogic.InstalledGuestInfo globalDef = readGlobalDefaultGuestDriver(ctx);
        if (globalDef != null && !globalDef.family.isEmpty()) {
            return globalDef.family;
        }
        if (instances != null) {
            boolean sawTurnip = false;
            for (Instance inst : instances) {
                TurnipLogic.InstalledGuestInfo gi = readInstalledGuestTurnip(ctx, inst);
                if (gi != null) {
                    if (TurnipLogic.FAMILY_PANVK.equals(gi.family)) return TurnipLogic.FAMILY_PANVK;
                    sawTurnip = true;
                }
            }
            if (sawTurnip) return TurnipLogic.FAMILY_TURNIP;
        }
        String custom = PrefsStore.getVkIcd(ctx);
        if (!custom.isEmpty()) return TurnipLogic.inferFamilyFromFileName(custom);
        String hostFam = activeHostDriverFamily(ctx);
        if (!hostFam.isEmpty()) return hostFam;
        GpuCatalogLogic.DeviceMatchResult match = GpuDeviceProbe.probeMatch(ctx, GpuDeviceProbe.cachedGpuRenderer());
        if (match.supported && !match.familyId.isEmpty()) return match.familyId;
        return TurnipLogic.FAMILY_TURNIP;
    }

    public static TurnipLogic.HostGpuState probeHostGpuState(Context ctx) {
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) {
            return TurnipLogic.HostGpuState.MISSING;
        }
        File hostFile = hostTurnipFile(ctx);
        boolean hasCustom = hostFile.isFile() && !PosixFs.isSymlink(hostFile) && hostFile.length() > 0;
        boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
            || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode) && isAutoSysVkEligible(ctx));
        boolean customReady = customAllowed && hasCustom && hostTurnipBlockedError(ctx).isEmpty();
        boolean customBlocked = customAllowed && hasCustom && !hostTurnipBlockedError(ctx).isEmpty();
        boolean hasSys = sysAllowed && hasSystemVulkanFeature(ctx);
        boolean sysReady = hasSys && hostSysVkBlockedError(ctx).isEmpty();
        boolean sysBlocked = hasSys && !hostSysVkBlockedError(ctx).isEmpty();

        if (WaylandServer.isRunning()) {
            if (WaylandServer.isGpuAvailable()) return TurnipLogic.HostGpuState.ACTIVE_DMABUF;
            if (customBlocked || sysBlocked) return TurnipLogic.HostGpuState.BLOCKED;
            if (customReady || sysReady) return TurnipLogic.HostGpuState.RUNTIME_FAILED;
            return TurnipLogic.HostGpuState.MISSING;
        }
        if (customReady || sysReady) return TurnipLogic.HostGpuState.READY_IDLE;
        if (customBlocked || sysBlocked) return TurnipLogic.HostGpuState.BLOCKED;
        return TurnipLogic.HostGpuState.MISSING;
    }

    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GuestTurnipSource.NONE;
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        if (readInstalledGuestTurnip(ctx, inst) != null) return TurnipLogic.GuestTurnipSource.FLAKE_TURNIP;
        File rf = inst.rootfsDir();
        if (rf.isDirectory()) {
            SharedNixStore.sharedNixDir(ctx);
            File fb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_VK_ICD);
            if (fb != null && fb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
            File panFb = GuestPathResolver.resolveGuestPath(rf, InstanceProvisioner.FALLBACK_PANVK_ICD);
            if (panFb != null && panFb.isFile()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        }
        return TurnipLogic.GuestTurnipSource.NONE;
    }

    public static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) {
        if (inst == null) return TurnipLogic.GpuState.SW_SHM;
        TurnipLogic.GuestTurnipSource guest = probeGuestTurnipSource(ctx, inst);
        boolean builtIn = (guest == TurnipLogic.GuestTurnipSource.FLAKE_TURNIP)
            || (!GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(inst.effectiveGuestGpuMode(ctx))
                && hasBuiltInGuestTurnip(ctx, inst.rootfsDir()));
        return TurnipLogic.classifyInstanceGpu(probeHostGpuState(ctx), guest, builtIn, inst.effectiveZink(ctx));
    }

    public static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        boolean hasGlobalCustom = !PrefsStore.getVkIcd(ctx).isEmpty();
        boolean anyReady = false;
        if (instances != null) {
            for (Instance inst : instances) {
                if (inst == null) continue;
                if (probeGuestTurnipSource(ctx, inst) != TurnipLogic.GuestTurnipSource.NONE
                        || (!GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(inst.effectiveGuestGpuMode(ctx))
                            && hasBuiltInGuestTurnip(ctx, inst.rootfsDir()))) {
                    anyReady = true;
                    break;
                }
            }
        }
        return TurnipLogic.classifyGlobalGpu(probeHostGpuState(ctx), hasGlobalCustom, anyReady, PrefsStore.isZinkEnabled(ctx));
    }
}
