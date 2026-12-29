package android.system;

public class StructStat {
    public final int st_mode;
    public final long st_size, st_dev, st_ino, st_mtime;

    StructStat(int mode, long[] fields) {
        st_mode = mode;
        st_size = fields[0];
        st_dev = fields[1];
        st_ino = fields[2];
        st_mtime = fields[3];
    }
}
