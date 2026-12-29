package android.system;

public class ErrnoException extends Exception {
    public final int errno;

    ErrnoException(int errno) { this.errno = errno; }
}
