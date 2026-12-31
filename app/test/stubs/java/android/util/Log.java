package android.util;

public class Log {
    public static int e(String tag, String message, Throwable cause) {
        System.err.println(tag + " " + message + " " + cause);
        return 0;
    }
}
