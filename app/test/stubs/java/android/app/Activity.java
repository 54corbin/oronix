package android.app;

public class Activity extends android.content.Context {
    public void runOnUiThread(Runnable task) { task.run(); }
}
