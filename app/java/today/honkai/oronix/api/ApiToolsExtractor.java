package today.honkai.oronix.api;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.PosixFs;

/**
 * Verified offline extractor and versioned cache manager for the companion-embedded
 * static arm64 multi-call binary {@code assets/bin/arm64-v8a/oronix-api-tools} inside
 * {@code today.honkai.oronix.api}.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Verifies {@code today.honkai.oronix.api} single-signer SHA-256 certificate and
 *       exclusive application UID BEFORE opening {@code sourceDir}.</li>
 *   <li>Reads directly from the verified {@link PackageInfo#applicationInfo}'s {@code sourceDir}
 *       with a bounded streaming read ({@code <= ApiBridgeLogic.MAX_ASSET_BYTES}).</li>
 *   <li>Validates static arm64 ELF64 structure (0 {@code PT_INTERP}, 0 {@code DT_NEEDED}) via
 *       {@link ApiBridgeLogic#validateStaticArm64ElfReason(byte[])} before writing to disk.</li>
 *   <li>Atomically stages {@code oronix-api-tools} ({@code 0555}) + relative applet symlinks
 *       planned by {@link ApiToolsLogic#plannedSymlinks(boolean)} and renames into
 *       {@code <noBackupFilesDir>/api-tools/<versionCode>-<lastUpdateTime>-t{0|1}/}.</li>
 *   <li>Gracefully degrades to {@code null} (never throws) when companion is absent, unverified,
 *       disabled, or missing the embedded tools asset.</li>
 * </ul>
 */
public final class ApiToolsExtractor {
    private static final String TAG = "Oronix";
    private static final String LOG_SOURCE = "ApiTools";
    private static final String CACHE_SUBDIR = "api-tools";
    private static final Object LOCK = new Object();

    private ApiToolsExtractor() {}

    /**
     * Extracts or reuses verified companion API tools into a versioned cache directory, pruning
     * stale versions that are not in {@code activeDirNames}. Must be called off the UI thread.
     */
    public static File extractOrReuse(Context ctx, boolean termuxCompat, Set<String> activeDirNames) {
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        try {
            CompanionPackageVerifier.VerifiedPackage vp =
                CompanionPackageVerifier.verifySameSignaturePackage(
                    app, ApiBridgeLogic.COMPANION_PACKAGE, 0, true);
            if (!vp.isOk() || !CompanionPackageVerifier.isApplicationUid(vp.uid)
                    || vp.packageInfo == null || vp.applicationInfo == null) {
                return null;
            }
            PackageInfo pi = vp.packageInfo;
            String sourceDir = vp.applicationInfo.sourceDir;
            if (sourceDir == null || sourceDir.isEmpty()) {
                return null;
            }
            File apkFile = new File(sourceDir);
            if (!apkFile.isFile()) {
                return null;
            }

            long versionCode = pi.getLongVersionCode();
            long lastUpdateTime = pi.lastUpdateTime;
            if (versionCode < 0L || lastUpdateTime < 0L) {
                return null;
            }
            String dirName = ApiToolsLogic.cacheDirName(versionCode, lastUpdateTime, termuxCompat);
            File cacheRoot = cacheRootDir(app);
            File targetDir = new File(cacheRoot, dirName);

            synchronized (LOCK) {
                if (isCacheDirReady(targetDir, termuxCompat)) {
                    pruneStaleDirsLocked(cacheRoot, dirName, activeDirNames);
                    return targetDir;
                }

                byte[] elfBytes = readAndValidateAsset(apkFile);
                if (elfBytes == null) {
                    pruneStaleDirsLocked(cacheRoot, null, activeDirNames);
                    return null;
                }

                if (!PosixFs.ensurePrivateDirNoFollow(cacheRoot, 0700)) {
                    Log.w(TAG, "Failed to prepare api-tools cache root: " + cacheRoot);
                    return null;
                }

                List<String> expectedLinks = ApiToolsLogic.plannedSymlinks(termuxCompat);
                File stagingDir = new File(cacheRoot, ".staging-"
                    + PosixFs.TMP_SEQ.incrementAndGet() + "-" + System.nanoTime());
                boolean committed = false;
                try {
                    if (!PosixFs.ensurePrivateDirNoFollow(stagingDir, 0700)) {
                        return null;
                    }
                    File stagedBin = new File(stagingDir, ApiBridgeLogic.TOOL_BIN_NAME);
                    PosixFs.writePrivateBytesAtomic(stagedBin, elfBytes, 0600);
                    Os.chmod(stagedBin.getPath(), 0555);
                    for (String linkName : expectedLinks) {
                        Os.symlink(ApiBridgeLogic.TOOL_BIN_NAME, new File(stagingDir, linkName).getPath());
                    }
                    Os.chmod(stagingDir.getPath(), 0755);

                    if (PosixFs.existsLstat(targetDir)) {
                        PosixFs.deleteRecursive(targetDir);
                    }
                    Os.rename(stagingDir.getPath(), targetDir.getPath());
                    committed = true;
                } finally {
                    if (!committed) {
                        PosixFs.deleteRecursive(stagingDir);
                    }
                }

                pruneStaleDirsLocked(cacheRoot, dirName, activeDirNames);
                AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                    "Extracted companion oronix-api-tools (" + dirName + ", " + elfBytes.length + " bytes)");
                return targetDir;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to extract companion api-tools", t);
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "api-tools extraction failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static File cacheRootDir(Context app) {
        File base = app.getNoBackupFilesDir();
        if (base == null) base = app.getFilesDir();
        return new File(base, CACHE_SUBDIR);
    }

    private static boolean isCacheDirReady(File dir, boolean termuxCompat) {
        if (dir == null) return false;
        try {
            StructStat dirSt = Os.lstat(dir.getPath());
            if (!OsConstants.S_ISDIR(dirSt.st_mode)) return false;

            File bin = new File(dir, ApiBridgeLogic.TOOL_BIN_NAME);
            StructStat binSt = Os.lstat(bin.getPath());
            if (!OsConstants.S_ISREG(binSt.st_mode)) return false;
            if (binSt.st_size <= 0L || binSt.st_size > ApiBridgeLogic.MAX_ASSET_BYTES) return false;
            if ((binSt.st_mode & 0555) != 0555) return false;

            List<String> expectedLinks = ApiToolsLogic.plannedSymlinks(termuxCompat);
            String[] entries = dir.list();
            if (entries == null || entries.length != 1 + expectedLinks.size()) {
                return false;
            }
            for (String linkName : expectedLinks) {
                File link = new File(dir, linkName);
                StructStat lSt = Os.lstat(link.getPath());
                if (!OsConstants.S_ISLNK(lSt.st_mode)) return false;
                if (!ApiBridgeLogic.TOOL_BIN_NAME.equals(Os.readlink(link.getPath()))) return false;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static byte[] readAndValidateAsset(File apkFile) {
        try (ZipFile zf = new ZipFile(apkFile)) {
            ZipEntry entry = zf.getEntry(ApiBridgeLogic.ASSET_REL_PATH);
            if (entry == null || entry.isDirectory()) {
                return null;
            }
            long declaredSize = entry.getSize();
            if (declaredSize > ApiBridgeLogic.MAX_ASSET_BYTES) {
                Log.w(TAG, "Companion api-tools asset exceeds safety cap (" + declaredSize + " bytes)");
                AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                    "Rejected oversized api-tools asset (" + declaredSize + " bytes)");
                return null;
            }
            byte[] data;
            try (InputStream in = zf.getInputStream(entry)) {
                data = PosixFs.readCappedBytes(
                    in, ApiBridgeLogic.MAX_ASSET_BYTES, null,
                    "Companion api-tools asset exceeds safety cap");
            }
            String err = ApiBridgeLogic.validateStaticArm64ElfReason(data);
            if (err != null) {
                Log.w(TAG, "Companion api-tools ELF validation failed: " + err);
                AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                    "Rejected companion api-tools asset: " + err);
                return null;
            }
            return data;
        } catch (Throwable t) {
            Log.w(TAG, "Failed reading companion api-tools from APK", t);
            AppLogStore.append("", AppLogStore.CAT_EVENT, LOG_SOURCE,
                "Failed reading api-tools asset: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static void pruneStaleDirsLocked(File cacheRoot, String keepName, Set<String> activeDirNames) {
        if (cacheRoot == null || !cacheRoot.isDirectory() || PosixFs.isSymlink(cacheRoot)) return;
        File[] kids = cacheRoot.listFiles();
        if (kids == null || kids.length == 0) return;
        List<String> names = new ArrayList<>(kids.length);
        for (File k : kids) {
            if (k != null) names.add(k.getName());
        }
        for (String stale : ApiToolsLogic.planStaleCacheRemovals(names, keepName, activeDirNames)) {
            PosixFs.deleteRecursive(new File(cacheRoot, stale));
        }
    }
}
