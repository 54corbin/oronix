package android.system;

import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Objects;

public class Os {
    static { System.loadLibrary("hostposix"); }

    // Treat FileDescriptor as an opaque handle without accessing JDK internals.
    private static final IdentityHashMap<FileDescriptor, Integer> fds = new IdentityHashMap<>();

    static native int[] flags();
    private static native int stat0(String path, int fd, long[] fields);
    private static native int open0(String path, int flags, int mode);
    private static native int read0(int fd, byte[] buf, int off, int len);
    private static native int close0(int fd);

    private static int checked(int result) throws ErrnoException {
        if (result < 0) throw new ErrnoException(-result);
        return result;
    }

    public static StructStat lstat(String path) throws ErrnoException {
        long[] fields = new long[4];
        return new StructStat(checked(stat0(path, -1, fields)), fields);
    }

    public static StructStat fstat(FileDescriptor fd) throws ErrnoException {
        long[] fields = new long[4];
        return new StructStat(checked(stat0(null, fds.get(fd), fields)), fields);
    }

    public static FileDescriptor open(String path, int flags, int mode) throws ErrnoException {
        FileDescriptor fd = new FileDescriptor();
        fds.put(fd, checked(open0(path, flags, mode)));
        return fd;
    }

    public static int read(FileDescriptor fd, byte[] buf, int off, int len) throws ErrnoException {
        Objects.checkFromIndexSize(off, len, buf.length);
        return checked(read0(fds.get(fd), buf, off, len));
    }

    public static void close(FileDescriptor fd) throws ErrnoException {
        checked(close0(fds.remove(fd)));
    }

    public static void chmod(String path, int mode) throws ErrnoException {
        try { Files.setAttribute(Path.of(path), "unix:mode", mode); }
        catch (IOException error) { throw new ErrnoException(5); }
    }

    public static void remove(String path) throws ErrnoException {
        try { Files.delete(Path.of(path)); }
        catch (IOException error) { throw new ErrnoException(5); }
    }

    // Compile-only declarations for unrelated PosixFs methods.
    public static native void mkdir(String path, int mode) throws ErrnoException;
    public static native String readlink(String path) throws ErrnoException;
    public static native void symlink(String target, String path) throws ErrnoException;
    public static native void rename(String from, String to) throws ErrnoException;
    public static native int write(FileDescriptor fd, byte[] b, int off, int len) throws InterruptedIOException;
    public static native void fsync(FileDescriptor fd) throws ErrnoException;
}
