package today.honkai.oronix.core;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Owns verified offline extraction and the versioned cache for one companion. */
public final class CompanionToolsExtractor {
    private static final String TAG = "Oronix";
    private final CompanionToolsLogic.Spec spec;
    private final Object lock = new Object();

    public CompanionToolsExtractor(CompanionToolsLogic.Spec spec) {
        this.spec = spec;
    }

    /** Call off the UI thread. Missing, unverified or unusable tools leave the session without a bind. */
    public File extractOrReuse(Context ctx, String cacheSuffix, List<String> expectedLinks,
                               Set<String> activeDirNames) {
        if (ctx == null || spec == null || expectedLinks == null) return null;
        try {
            Context app = ctx.getApplicationContext();
            CompanionPackageVerifier.VerifiedPackage vp =
                CompanionPackageVerifier.verifySameSignaturePackage(app, spec.companionPackage, 0, true);
            if (!vp.isOk() || !CompanionPackageVerifier.isApplicationUid(vp.uid)
                    || vp.packageInfo == null || vp.applicationInfo == null) {
                return null;
            }
            String sourceDir = vp.applicationInfo.sourceDir;
            if (sourceDir == null || sourceDir.isEmpty()) return null;
            File apkFile = new File(sourceDir);
            if (!apkFile.isFile()) return null;

            PackageInfo pi = vp.packageInfo;
            String dirName = CompanionToolsLogic.cacheDirName(
                pi.getLongVersionCode(), pi.lastUpdateTime, cacheSuffix);
            Set<String> links = new LinkedHashSet<>(expectedLinks);
            if (links.size() != expectedLinks.size() || links.contains(spec.toolBinName)) return null;
            for (String name : links) {
                if (!CompanionToolsLogic.isSafeCacheEntryName(name)) return null;
            }
            File base = app.getNoBackupFilesDir();
            if (base == null) base = app.getFilesDir();
            if (base == null) return null;
            File cacheRoot = new File(base, spec.cacheSubdir);
            File targetDir = new File(cacheRoot, dirName);

            synchronized (lock) {
                if (PosixFs.isSymlink(cacheRoot)) return null;
                if (isCacheDirReady(targetDir, links)) {
                    pruneStaleDirsLocked(cacheRoot, dirName, activeDirNames);
                    return targetDir;
                }

                byte[] data = readAndValidateAsset(apkFile);
                if (data == null) {
                    pruneStaleDirsLocked(cacheRoot, null, activeDirNames);
                    return null;
                }
                if (!PosixFs.ensurePrivateDirNoFollow(cacheRoot, 0700)) {
                    Log.w(TAG, "Failed to prepare " + spec.cacheSubdir + " cache root");
                    return null;
                }
                publish(targetDir, data, links);
                pruneStaleDirsLocked(cacheRoot, dirName, activeDirNames);
                logEvent("Extracted companion " + spec.toolBinName + " (" + dirName + ", " + data.length + " bytes)");
                return targetDir;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to extract companion " + spec.cacheSubdir, t);
            logEvent(spec.cacheSubdir + " extraction failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private boolean isCacheDirReady(File dir, Set<String> expectedLinks) {
        try {
            if (!OsConstants.S_ISDIR(Os.lstat(dir.getPath()).st_mode)) return false;
            String[] entries = dir.list();
            if (entries == null || entries.length != 1 + expectedLinks.size()) return false;

            StructStat bin = Os.lstat(new File(dir, spec.toolBinName).getPath());
            if (!OsConstants.S_ISREG(bin.st_mode) || (bin.st_mode & 07777) != 0555) return false;
            if (bin.st_size <= 0L || bin.st_size > spec.maxAssetBytes) return false;

            for (String linkName : expectedLinks) {
                String path = new File(dir, linkName).getPath();
                if (!OsConstants.S_ISLNK(Os.lstat(path).st_mode)) return false;
                if (!spec.toolBinName.equals(Os.readlink(path))) return false;
            }
            return true;
        } catch (ErrnoException ignored) {
            return false;
        }
    }

    private byte[] readAndValidateAsset(File apkFile) {
        try (ZipFile zf = new ZipFile(apkFile)) {
            ZipEntry entry = zf.getEntry(spec.assetRelPath);
            if (entry == null || entry.isDirectory()) return null;
            long declaredSize = entry.getSize();
            if (declaredSize > spec.maxAssetBytes) {
                Log.w(TAG, "Companion " + spec.cacheSubdir + " asset exceeds safety cap (" + declaredSize + " bytes)");
                logEvent("Rejected oversized " + spec.cacheSubdir + " asset (" + declaredSize + " bytes)");
                return null;
            }
            byte[] data;
            try (InputStream in = zf.getInputStream(entry)) {
                data = PosixFs.readCappedBytes(in, spec.maxAssetBytes, null,
                    "Companion " + spec.cacheSubdir + " asset exceeds safety cap");
            }
            String err = CompanionToolsLogic.validateStaticArm64ElfReason(data, spec.maxAssetBytes);
            if (err != null) {
                Log.w(TAG, "Companion " + spec.cacheSubdir + " ELF validation failed: " + err);
                logEvent("Rejected companion " + spec.cacheSubdir + " asset: " + err);
                return null;
            }
            return data;
        } catch (Throwable t) {
            Log.w(TAG, "Failed reading companion " + spec.cacheSubdir + " from APK", t);
            logEvent("Failed reading " + spec.cacheSubdir + " asset: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private void publish(File targetDir, byte[] data, Set<String> expectedLinks)
            throws IOException, ErrnoException {
        File stagingDir = new File(targetDir.getParentFile(), ".staging-"
            + PosixFs.TMP_SEQ.incrementAndGet() + "-" + System.nanoTime());
        Os.mkdir(stagingDir.getPath(), 0700);
        boolean committed = false;
        try {
            File stagedBin = new File(stagingDir, spec.toolBinName);
            PosixFs.writePrivateBytesAtomic(stagedBin, data, 0600);
            Os.chmod(stagedBin.getPath(), 0555);
            for (String linkName : expectedLinks) {
                Os.symlink(spec.toolBinName, new File(stagingDir, linkName).getPath());
            }
            Os.chmod(stagingDir.getPath(), 0755);
            if (PosixFs.existsLstat(targetDir)) PosixFs.deleteRecursive(targetDir);
            Os.rename(stagingDir.getPath(), targetDir.getPath());
            committed = true;
        } finally {
            if (!committed) PosixFs.deleteRecursive(stagingDir);
        }
    }

    private static void pruneStaleDirsLocked(File cacheRoot, String keepName, Set<String> activeDirNames) {
        if (PosixFs.isSymlink(cacheRoot)) return;
        String[] names = cacheRoot.list();
        if (names == null) return;
        for (String stale : CompanionToolsLogic.planStaleCacheRemovals(
                Arrays.asList(names), keepName, activeDirNames)) {
            PosixFs.deleteRecursive(new File(cacheRoot, stale));
        }
    }

    private void logEvent(String message) {
        AppLogStore.append("", AppLogStore.CAT_EVENT, spec.logSource, message);
    }
}
