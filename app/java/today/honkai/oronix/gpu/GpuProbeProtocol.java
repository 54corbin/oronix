package today.honkai.oronix.gpu;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;

/** Private, synchronous wire contract. Keep the client independent of the service's JNI entry points. */
final class GpuProbeProtocol {
    static final String SERVICE_CLASS = "today.honkai.oronix.gpu.GpuProbeService";
    static final String SERVICE_DESCRIPTOR = "today.honkai.oronix.gpu.IGpuProbeService";
    static final int TX_PROBE_SYSVK = IBinder.FIRST_CALL_TRANSACTION;
    static final int TX_PREFLIGHT_GPU = IBinder.FIRST_CALL_TRANSACTION + 1;

    private GpuProbeProtocol() {}

    abstract static class ServiceStub extends Binder {
        ServiceStub() {
            attachInterface(null, SERVICE_DESCRIPTOR);
        }

        abstract String probeSystemVulkan();
        abstract String preflight(int targetMode, String driverPath);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (Binder.getCallingUid() != Process.myUid()) {
                throw new SecurityException("Unauthorized GPU probe caller");
            }
            if (code != TX_PROBE_SYSVK && code != TX_PREFLIGHT_GPU) {
                return super.onTransact(code, data, reply, flags);
            }
            if (reply == null || (flags & IBinder.FLAG_ONEWAY) != 0) return false;
            data.enforceInterface(SERVICE_DESCRIPTOR);
            if (code == TX_PROBE_SYSVK) {
                if (data.dataAvail() != 0) throw new IllegalArgumentException("Unexpected probe arguments");
                String summary = probeSystemVulkan();
                reply.writeNoException();
                reply.writeString(summary);
            } else {
                if (data.dataAvail() < 8) throw new IllegalArgumentException("Missing preflight arguments");
                int targetMode = data.readInt();
                String driverPath = data.readString();
                if (!GpuProbeLogic.validTarget(targetMode, driverPath) || data.dataAvail() != 0) {
                    throw new IllegalArgumentException("Invalid GPU target");
                }
                String error = preflight(targetMode, driverPath);
                reply.writeNoException();
                reply.writeBoolean(error.isEmpty());
                reply.writeString(error);
            }
            return true;
        }
    }

    static GpuProbeLogic.Result transact(IBinder remote, int code, int mode, String path) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            if (code == TX_PREFLIGHT_GPU) {
                data.writeInt(mode);
                data.writeString(path);
            }
            if (!remote.transact(code, data, reply, 0)) return GpuProbeLogic.UNAVAILABLE;
            reply.readException();
            if (code == TX_PROBE_SYSVK) {
                String summary = reply.readString();
                if (summary == null || reply.dataAvail() != 0) return GpuProbeLogic.UNAVAILABLE;
                return GpuProbeLogic.probeReply(summary);
            }
            boolean ok = reply.readBoolean();
            String error = reply.readString();
            if (error == null || reply.dataAvail() != 0 || (ok && !error.isEmpty())) {
                return GpuProbeLogic.UNAVAILABLE;
            }
            return GpuProbeLogic.preflightReply(ok, error);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
