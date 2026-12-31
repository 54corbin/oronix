package today.honkai.oronix.waylandlab;

import android.app.Activity;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.TextView;
import java.io.IOException;

/** Two independent Android panel windows in a disposable test process. */
public final class LabActivity extends Activity implements SurfaceHolder.Callback {
    static { System.loadLibrary("waylandlab"); }

    private final SurfaceView[] panels = new SurfaceView[2];
    private ParcelFileDescriptor stop;
    private TextView status;
    private Thread worker;

    // The presenter has a process-wide completion callback. Serialize activity recreation.
    private native void runLab(Surface left, Surface right, String path, int cancel, boolean dma, String driver);

    private void result(String text) {
        Thread sender = Thread.currentThread();
        runOnUiThread(() -> {
            if (worker == sender) status.setText(text);
        });
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        status = new TextView(this);
        status.setGravity(Gravity.CENTER_HORIZONTAL);
        status.setPadding(0, 100, 0, 0);
        status.setText("Oronix  /  Wayland Lab");
        setContentView(status);
        status.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            int width = status.getWidth();
            int height = status.getHeight();
            for (int i = 0; i < 2; i++) {
                SurfaceView panel = panels[i] = new SurfaceView(this);
                panel.getHolder().addCallback(this);
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    width * 45 / 100, height / 2, WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.OPAQUE);
                p.gravity = Gravity.CENTER;
                p.x = (2 * i - 1) * width / 4;
                p.token = status.getWindowToken();
                p.setTitle("Wayland Lab " + (i + 1));
                getWindowManager().addView(panel, p);
            }
        });
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {}

    @Override public void surfaceChanged(SurfaceHolder holder, int fmt, int width, int height) {
        if (stop != null || panels[0] == null || panels[1] == null) return;
        Surface left = panels[0].getHolder().getSurface();
        Surface right = panels[1].getHolder().getSurface();
        if (!left.isValid() || !right.isValid()) return;
        final ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            status.setText("Cannot create cancellation pipe");
            return;
        }
        stop = pipe[1];
        boolean dma = getIntent().getBooleanExtra("dmabuf", false);
        status.setText("Running   Wayland Lab");
        worker = new Thread(() -> {
            try (ParcelFileDescriptor read = pipe[0]) {
                synchronized (LabActivity.class) {
                    java.io.File driver = new java.io.File(getCacheDir(), "driver.so");
                    runLab(left, right, getCacheDir() + "/wayland", read.getFd(), dma,
                           dma && driver.isFile() ? driver.getAbsolutePath() : null);
                }
            } catch (IOException e) {
                result("Cancellation pipe failed");
            }
        }, "wl-lab");
        worker.start();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        if (stop == null) return;
        worker = null;
        status.setText("Stopped");
        try { stop.close(); } catch (IOException ignored) {}
        stop = null;
    }

    @Override protected void onDestroy() {
        for (SurfaceView panel : panels) {
            if (panel != null) getWindowManager().removeViewImmediate(panel);
        }
        super.onDestroy();
    }
}
