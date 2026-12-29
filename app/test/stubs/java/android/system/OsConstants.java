package android.system;

public class OsConstants {
    private static final int[] flags = Os.flags();
    public static final int O_RDONLY = flags[0], O_NOFOLLOW = flags[1], O_NONBLOCK = flags[2], O_CLOEXEC = flags[3];
    public static final int O_WRONLY = flags[4], O_CREAT = flags[5], O_EXCL = flags[6];
    public static final int ENOENT = 2, EEXIST = 17;

    public static boolean S_ISSOCK(int mode) { return (mode & 0170000) == 0140000; }
    public static boolean S_ISREG(int mode)  { return (mode & 0170000) == 0100000; }
    public static boolean S_ISDIR(int mode)  { return (mode & 0170000) == 0040000; }
    public static boolean S_ISLNK(int mode)  { return (mode & 0170000) == 0120000; }
}
