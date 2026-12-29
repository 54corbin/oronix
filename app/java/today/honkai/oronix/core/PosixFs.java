package today.honkai.oronix.core;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * POSIX filesystem utilities: symlink-safe recursive delete, atomic/if-changed text writes,
 * symlink replacement, safe directory creation, asset helpers, gzip check, and stat-cached SHA-256.
 */
public final class PosixFs {
    public static final AtomicLong TMP_SEQ = new AtomicLong();
    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    private static final class CachedSha {
        final long dev;
        final long ino;
        final long size;
        final long mtimeSec;
        final long lastModMs;
        final String sha;

        CachedSha(long dev, long ino, long size, long mtimeSec, long lastModMs, String sha) {
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.mtimeSec = mtimeSec;
            this.lastModMs = lastModMs;
            this.sha = sha;
        }
    }

    private static final Map<String, CachedSha> SHA_CACHE = new HashMap<>();

    private PosixFs() {}

    public static boolean ensurePrivateDirNoFollow(File dir, int mode) {
        if (dir == null) return false;
        try {
            StructStat st = null;
            try {
                st = Os.lstat(dir.getPath());
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return false;
            }
            if (st == null) {
                File parent = dir.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                try {
                    Os.mkdir(dir.getPath(), mode);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EEXIST) return false;
                }
                st = Os.lstat(dir.getPath());
            }
            if (st == null || OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                return false;
            }
            Os.chmod(dir.getPath(), mode);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean ensureSafeSubdir(File dir, String rootPrefix, int mode) {
        try {
            StructStat st = null;
            try {
                st = Os.lstat(dir.getPath());
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return false;
            }
            if (st == null) {
                try {
                    Os.mkdir(dir.getPath(), mode);
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.EEXIST) return false;
                }
                st = Os.lstat(dir.getPath());
            }
            if (st == null || OsConstants.S_ISLNK(st.st_mode) || !OsConstants.S_ISDIR(st.st_mode)) {
                return false;
            }
            return dir.getCanonicalPath().startsWith(rootPrefix);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void deleteRecursive(File f) {
        if (f == null) return;
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || !OsConstants.S_ISDIR(mode)) {
                Os.remove(f.getPath());
                return;
            }
            if ((mode & 0700) != 0700) {
                try { Os.chmod(f.getPath(), mode | 0700); } catch (Throwable ignored) {}
            }
        } catch (Throwable e) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    public static boolean isValidGzipFile(File f) {
        if (f == null || !f.isFile() || f.length() < 18) return false;
        byte[] head = new byte[2];
        try (FileInputStream in = new FileInputStream(f)) {
            return MirrorLogic.isGzipHeader(head, in.read(head));
        } catch (IOException e) {
            return false;
        }
    }

    public static boolean existsLstat(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    public static String readlinkOrNull(File f) {
        try {
            return Os.readlink(f.getPath());
        } catch (Throwable e) {
            return null;
        }
    }

    public static boolean isSymlink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean isSocketNoFollow(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean isRegularFileNoFollow(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISREG(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable e) {
            return false;
        }
    }

    public static void replaceSymlink(File link, String target) {
        try {
            if (link.getParentFile() != null) link.getParentFile().mkdirs();
            if (existsLstat(link)) {
                if (!isSymlink(link)) return;
                Os.remove(link.getPath());
            }
            Os.symlink(target, link.getPath());
        } catch (Throwable ignored) {}
    }

    public static void removeIfFileOrSymlink(File f) {
        if (f == null) return;
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode) || OsConstants.S_ISREG(mode)) {
                Os.remove(f.getPath());
            }
        } catch (Throwable ignored) {}
    }

    public static boolean isValidRegularFile(File f, long maxBytes) {
        if (f == null || maxBytes <= 0L || isSymlink(f) || !f.isFile()) return false;
        long len = f.length();
        return len > 0L && len <= maxBytes;
    }

    /** Atomically replaces a symlink or regular file with a symlink (never touches directories). */
    public static void replaceFileWithSymlinkAtomic(File link, String target) {
        File parent = link.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, "." + link.getName() + ".oronix."
            + TMP_SEQ.incrementAndGet() + "." + System.nanoTime() + ".tmp");
        boolean created = false;
        try {
            try {
                int mode = Os.lstat(link.getPath()).st_mode;
                if (!OsConstants.S_ISLNK(mode) && !OsConstants.S_ISREG(mode)) return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) return;
            }
            Os.symlink(target, tmp.getPath());
            created = true;
            Os.rename(tmp.getPath(), link.getPath());
        } catch (Throwable ignored) {
            if (created) removeIfFileOrSymlink(tmp);
        }
    }

    public static boolean isDirEmpty(File dir) {
        String[] list = dir.list();
        return list == null || list.length == 0;
    }

    static void copyAssetIfAbsent(Context ctx, String assetPath, File dst) {
        if (dst.exists()) return;
        try {
            if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
            try (InputStream in = ctx.getApplicationContext().getAssets().open(assetPath);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {}
    }

    public static byte[] readAssetBytes(Context ctx, String assetPath) {
        try (InputStream in = ctx.getApplicationContext().getAssets().open(assetPath);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    public static String readTrimmed(File f) {
        if (!f.isFile()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (Throwable e) {
            return "";
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256").digest(data);
            return hexLower(dig);
        } catch (Throwable e) {
            return "";
        }
    }

    public static String fileSha256(File f) {
        if (f == null) return "";
        StructStat st;
        try {
            st = Os.lstat(f.getPath());
            if (!OsConstants.S_ISREG(st.st_mode)) return "";
        } catch (Throwable e) {
            return "";
        }
        String key = f.getPath();
        long lm = f.lastModified();
        synchronized (SHA_CACHE) {
            CachedSha c = SHA_CACHE.get(key);
            if (c != null && c.dev == st.st_dev && c.ino == st.st_ino
                    && c.size == st.st_size && c.mtimeSec == st.st_mtime && c.lastModMs == lm) {
                return c.sha;
            }
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 65536)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            String sha = hexLower(md.digest());
            synchronized (SHA_CACHE) {
                if (SHA_CACHE.size() > 64) SHA_CACHE.clear();
                SHA_CACHE.put(key, new CachedSha(st.st_dev, st.st_ino, st.st_size, st.st_mtime, lm, sha));
            }
            return sha;
        } catch (Throwable e) {
            return "";
        }
    }

    public static String hexLower(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = HEX_LOWER[v >>> 4];
            out[i * 2 + 1] = HEX_LOWER[v & 0x0f];
        }
        return new String(out);
    }

    public static boolean constantTimeEqualsAscii(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
            a.getBytes(StandardCharsets.US_ASCII),
            b.getBytes(StandardCharsets.US_ASCII));
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            throw new IllegalArgumentException("Malformed hex string");
        }
        int len = hex.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = hexNibble(hex.charAt(i * 2));
            int lo = hexNibble(hex.charAt(i * 2 + 1));
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex character");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static int hexNibble(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /**
     * Reads up to {@code maxBytes} from a private regular file, or returns {@code null}.
     * Open without following symlinks or waiting on a FIFO before fstat, and close on exec.
     */
    public static byte[] readPrivateBytesNoFollow(File f, int maxBytes) {
        if (f == null || maxBytes <= 0) return null;
        FileDescriptor fd = null;
        try {
            fd = Os.open(f.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L || st.st_size > maxBytes) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) st.st_size);
            byte[] buf = new byte[Math.min(4096, maxBytes)];
            int total = 0;
            while (true) {
                int n = Os.read(fd, buf, 0, buf.length);
                if (n <= 0) break;
                if (n > maxBytes - total) return null;
                total += n;
                out.write(buf, 0, n);
            }
            return out.size() > 0 ? out.toByteArray() : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }

    /** Decodes {@link #readPrivateBytesNoFollow} as UTF-8, or returns {@code null}. */
    public static String readPrivateTextNoFollow(File f, int maxBytes) {
        byte[] raw = readPrivateBytesNoFollow(f, maxBytes);
        return raw != null ? new String(raw, StandardCharsets.UTF_8) : null;
    }

    /** Creates a new file exclusively via {@code O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW} with {@code mode}. */
    public static FileOutputStream openExclusiveNoFollow(File f, int mode) throws IOException {
        if (f == null) throw new IOException("Target file is null");
        FileDescriptor fd = null;
        try {
            fd = Os.open(f.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW,
                mode);
            FileOutputStream fos = new FileOutputStream(fd);
            fd = null; /* Ownership transferred to FileOutputStream. */
            return fos;
        } catch (ErrnoException e) {
            throw new IOException("Failed to open exclusive file " + f.getPath() + ": " + e.getMessage(), e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }

    /** Reads all bytes from {@code in} up to {@code maxBytes}, honoring cooperative cancellation on every chunk. */
    public static byte[] readCappedBytes(InputStream in, int maxBytes,
                                         HttpClient.CancelToken cancel,
                                         String tooLargeMessage) throws IOException {
        if (in == null) throw new IOException("Input stream is null");
        String limitMsg = (tooLargeMessage != null && !tooLargeMessage.isEmpty())
            ? tooLargeMessage
            : ("Response exceeds " + maxBytes + " byte limit");
        if (maxBytes < 0) throw new IOException(limitMsg);
        if (cancel != null) cancel.check();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (cancel != null) cancel.check();
            if (n > maxBytes - bos.size()) {
                throw new IOException(limitMsg);
            }
            bos.write(buf, 0, n);
        }
        if (cancel != null) cancel.check();
        return bos.toByteArray();
    }

    /** Reads UTF-8 text from {@code in} up to {@code maxBytes}, honoring cooperative cancellation on every chunk. */
    public static String readCappedUtf8(InputStream in, int maxBytes,
                                        HttpClient.CancelToken cancel,
                                        String tooLargeMessage) throws IOException {
        return new String(readCappedBytes(in, maxBytes, cancel, tooLargeMessage), StandardCharsets.UTF_8);
    }

    static void copyFileIfDiff(File src, File dst) {
        if (dst.isFile() && !isSymlink(dst) && dst.length() == src.length()) {
            String s = fileSha256(src);
            if (!s.isEmpty() && s.equals(fileSha256(dst))) return;
        }
        try {
            if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
            File tmp = new File(dst.getParentFile(), dst.getName() + ".tmp");
            try (InputStream in = new BufferedInputStream(new FileInputStream(src), 65536);
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            dst.delete();
            if (!tmp.renameTo(dst)) tmp.delete();
        } catch (Throwable ignored) {}
    }

    public static long dirSizeNoFollow(File f) {
        if (f == null) return 0L;
        StructStat st;
        try {
            st = Os.lstat(f.getPath());
        } catch (Throwable e) {
            return 0L;
        }
        if (OsConstants.S_ISLNK(st.st_mode)) return 0L;
        if (!OsConstants.S_ISDIR(st.st_mode)) return st.st_size;
        long total = 0L;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) total += dirSizeNoFollow(c);
        }
        return total;
    }

    public static void writeTextIfChanged(File f, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (f.isFile() && f.length() == bytes.length) {
            byte[] cur = Files.readAllBytes(f.toPath());
            if (Arrays.equals(cur, bytes)) return;
        }
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, "." + f.getName() + "." + TMP_SEQ.incrementAndGet() + ".tmp");
        boolean committed = false;
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            try {
                Os.rename(tmp.getPath(), f.getPath());
            } catch (ErrnoException e) {
                throw new IOException("Atomic replace failed for " + f.getPath() + ": " + e.getMessage(), e);
            }
            committed = true;
        } finally {
            if (!committed) tmp.delete();
        }
    }

    /**
     * Atomically writes {@code bytes} to {@code target} with restrictive permissions (e.g. {@code 0600})
     * via a sibling temp file opened with {@code O_CREAT | O_EXCL | O_NOFOLLOW}, rejecting symlink
     * parent directories and symlink/directory targets.
     */
    public static void writePrivateBytesAtomic(File target, byte[] bytes, int mode) throws IOException {
        if (target == null) throw new IOException("Target file is null");
        if (bytes == null) throw new IOException("Content bytes are null");
        File parent = target.getParentFile();
        if (parent != null) {
            if (isSymlink(parent)) {
                throw new IOException("Refusing to write into symlink directory: " + parent.getPath());
            }
            if (!parent.isDirectory()) {
                parent.mkdirs();
            }
            if (isSymlink(parent) || !parent.isDirectory()) {
                throw new IOException("Unable to prepare directory: " + parent.getPath());
            }
        }
        try {
            StructStat st = Os.lstat(target.getPath());
            if (OsConstants.S_ISLNK(st.st_mode) || OsConstants.S_ISDIR(st.st_mode)) {
                throw new IOException("Refusing to overwrite symlink or directory: " + target.getPath());
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) {
                throw new IOException("lstat failed for " + target.getPath() + ": " + e.getMessage(), e);
            }
        }
        writeBytesTempAndRename(target, bytes, mode);
    }

    /**
     * Atomically writes UTF-8 text to {@code f} with restrictive permissions (e.g. {@code 0600})
     * using {@code O_CREAT | O_EXCL | O_NOFOLLOW} on a sibling temp file, never following symlinks.
     */
    public static void writePrivateTextIfChanged(File f, String content, int mode) throws IOException {
        if (f == null) throw new IOException("Target file is null");
        if (content == null) throw new IOException("Content is null");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        try {
            StructStat st = Os.lstat(f.getPath());
            if (OsConstants.S_ISREG(st.st_mode) && st.st_size == bytes.length) {
                byte[] cur = Files.readAllBytes(f.toPath());
                if (Arrays.equals(cur, bytes)) {
                    if ((st.st_mode & 0777) != mode) {
                        Os.chmod(f.getPath(), mode);
                    }
                    return;
                }
            } else if (OsConstants.S_ISLNK(st.st_mode)) {
                Os.remove(f.getPath());
            } else if (OsConstants.S_ISDIR(st.st_mode)) {
                throw new IOException("Refusing to overwrite directory: " + f.getPath());
            }
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) {
                throw new IOException("lstat failed for " + f.getPath() + ": " + e.getMessage(), e);
            }
        }
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        writeBytesTempAndRename(f, bytes, mode);
    }

    private static void writeBytesTempAndRename(File target, byte[] bytes, int mode) throws IOException {
        File parent = target.getParentFile();
        byte[] rnd = new byte[8];
        RNG.nextBytes(rnd);
        File tmp = new File(parent, "." + target.getName() + "." + TMP_SEQ.incrementAndGet()
            + "." + hexLower(rnd) + ".tmp");
        FileDescriptor fd = null;
        boolean committed = false;
        try {
            fd = Os.open(tmp.getPath(),
                OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW, mode);
            int off = 0;
            while (off < bytes.length) {
                int w = Os.write(fd, bytes, off, bytes.length - off);
                if (w <= 0) throw new IOException("Short write for " + target.getPath());
                off += w;
            }
            Os.fsync(fd);
            Os.close(fd);
            fd = null;
            Os.chmod(tmp.getPath(), mode);
            Os.rename(tmp.getPath(), target.getPath());
            committed = true;
        } catch (ErrnoException | InterruptedIOException e) {
            throw new IOException("Atomic private write failed for " + target.getPath() + ": " + e.getMessage(), e);
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
            if (!committed) removeIfFileOrSymlink(tmp);
        }
    }
}
