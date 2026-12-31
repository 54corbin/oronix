package android.os;

/** Deliver launch events inline on the host. */
public class Handler {
    public Handler(Looper looper) {}
    public boolean post(Runnable task) {
        task.run();
        return true;
    }
}
