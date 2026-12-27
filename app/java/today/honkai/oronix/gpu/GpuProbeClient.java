package today.honkai.oronix.gpu;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One binding per request. Never wait for callbacks on the main looper. */
final class GpuProbeClient implements ServiceConnection, IBinder.DeathRecipient {
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private final CountDownLatch connected = new CountDownLatch(1);
    private final GpuProbeLogic.Transaction transaction = new GpuProbeLogic.Transaction();
    private volatile IBinder remote;

    private GpuProbeClient() {}

    static GpuProbeLogic.Result probeSystemVulkan(Context ctx) {
        return call(ctx, GpuProbeProtocol.TX_PROBE_SYSVK, 0, null);
    }

    static GpuProbeLogic.Result preflightCustomIcd(Context ctx, String path) {
        return call(ctx, GpuProbeProtocol.TX_PREFLIGHT_GPU, GpuProbeLogic.CUSTOM_ICD, path);
    }

    static GpuProbeLogic.Result preflightSystemVulkan(Context ctx) {
        return call(ctx, GpuProbeProtocol.TX_PREFLIGHT_GPU, GpuProbeLogic.SYSVK, null);
    }

    private static GpuProbeLogic.Result call(Context ctx, int code, int mode, String path) {
        if (ctx == null || Looper.myLooper() == Looper.getMainLooper()) return GpuProbeLogic.UNAVAILABLE;
        // Diagnostics and a custom ICD load can otherwise race for the same native GPU state.
        synchronized (GpuProbeClient.class) {
            return new GpuProbeClient().request(ctx.getApplicationContext(), code, mode, path);
        }
    }

    private GpuProbeLogic.Result request(Context app, int code, int mode, String path) {
        Intent intent = new Intent().setClassName(app, GpuProbeProtocol.SERVICE_CLASS);
        try {
            if (!app.bindService(intent, Context.BIND_AUTO_CREATE, Runnable::run, this)
                    || !connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return GpuProbeLogic.UNAVAILABLE;
            }
            IBinder binder = remote;
            if (binder == null) return GpuProbeLogic.UNAVAILABLE;
            new Thread(() -> execute(binder, code, mode, path), "GpuProbeIPC").start();
            return transaction.await(GpuProbeLogic.EXECUTION_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return transaction.complete(GpuProbeLogic.UNAVAILABLE);
        } catch (RuntimeException e) {
            return transaction.complete(GpuProbeLogic.UNAVAILABLE);
        } finally {
            try { app.unbindService(this); } catch (RuntimeException ignored) {}
        }
    }

    private void execute(IBinder binder, int code, int mode, String path) {
        try {
            binder.linkToDeath(this, 0);
            try {
                if (!transaction.start()) return;
                transaction.complete(GpuProbeProtocol.transact(binder, code, mode, path));
            } finally {
                binder.unlinkToDeath(this, 0);
            }
        } catch (DeadObjectException e) {
            transaction.disconnected();
        } catch (RemoteException | RuntimeException e) {
            transaction.complete(GpuProbeLogic.UNAVAILABLE);
        }
    }

    @Override public void onServiceConnected(ComponentName name, IBinder service) {
        remote = service;
        connected.countDown();
    }

    @Override public void binderDied() {
        transaction.disconnected();
        connected.countDown();
    }

    @Override public void onServiceDisconnected(ComponentName name) { binderDied(); }
    @Override public void onBindingDied(ComponentName name) { binderDied(); }
    @Override public void onNullBinding(ComponentName name) { binderDied(); }
}
