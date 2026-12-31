package today.honkai.oronix.portal;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.GuestScriptSync;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.GuestLaunchSpec;
import today.honkai.oronix.platform.GuestProcessLauncher;
import today.honkai.oronix.platform.ReliabilityMonitor;

/**
 * XDG {@code org.freedesktop.portal.FileChooser} v3 handler. Saving and folder selection always use a
 * Linux dialog. Opening may use Android SAF, which returns the guest path of a file that is already
 * mounted and a read-only temporary copy of any other file.
 */
final class PortalFileChooser {
    private static final String TAG = "Oronix";
    private static final String GUEST_PORTAL_DIR = "/run/user/0/portal";
    private static final int MAX_NATIVE_STDERR_BYTES = 8 * 1024;
    private static final int MAX_NATIVE_OUTPUT_BYTES = 4 * 1024 * 1024;
    private static final long MISSING_CHOOSER_TOAST_COOLDOWN_MS = 15_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<Integer, ActiveRequest> PICKERS = new ConcurrentHashMap<>();
    private static final AtomicInteger PICKER_SEQ = new AtomicInteger(1);
    private static final AtomicLong LAST_MISSING_CHOOSER_TOAST_MS = new AtomicLong(Long.MIN_VALUE);

    private static final class NativeProc {
        final int pid;
        final PortalFileChooserLogic.CancelGate gate = new PortalFileChooserLogic.CancelGate();

        NativeProc(int pid) {
            this.pid = pid;
        }
    }

    private static final class ActiveRequest {
        final PortalFileChooser owner;
        final int pickerId;
        final String handle;
        final String sender;
        final int notifId;
        final String notifTitle;
        final Intent safIntent;
        final AtomicBoolean resultHandled = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        private final Object nativeLock = new Object();
        private NativeProc activeProc;
        volatile boolean cancelled;
        volatile PortalActivity activity;

        ActiveRequest(PortalFileChooser owner, int pickerId, String handle, String sender,
                      int notifId, String notifTitle, Intent safIntent) {
            this.owner = owner;
            this.pickerId = pickerId;
            this.handle = handle;
            this.sender = sender;
            this.notifId = notifId;
            this.notifTitle = notifTitle;
            this.safIntent = safIntent;
        }

        boolean attachNativeProc(NativeProc proc) {
            synchronized (nativeLock) {
                if (cancelled || finished.get()) return false;
                activeProc = proc;
                return true;
            }
        }

        void clearNativeProc(NativeProc proc) {
            synchronized (nativeLock) {
                if (activeProc == proc) activeProc = null;
            }
        }

        void cancel(boolean emitResponse) {
            NativeProc procToKill;
            synchronized (nativeLock) {
                cancelled = true;
                procToKill = activeProc;
                activeProc = null;
            }
            if (procToKill != null && procToKill.gate.tryBeginKill()) {
                int p = procToKill.pid;
                ReliabilityMonitor.markUserKilledPid(p);
                Thread killer = new Thread(() -> {
                    try {
                        PtyBridge.killGroup(p, false);
                    } finally {
                        procToKill.gate.finishKill();
                    }
                }, "PortalKill-" + pickerId);
                killer.setDaemon(true);
                try {
                    killer.start();
                } catch (Throwable t) {
                    procToKill.gate.finishKill();
                }
            }
            if (!finished.compareAndSet(false, true)) return;
            PICKERS.remove(pickerId, this);
            owner.activeByHandle.remove(handle, this);
            owner.dbus.cancelNotif(notifId);
            PortalActivity act = activity;
            if (act != null) MAIN.post(act::finishSafely);
            /* Always include an empty uris array on FileChooser responses: GTK4 4.24 dereferences uris without checking NULL. */
            if (emitResponse) owner.dbus.sendResponseAsync(handle, sender, 1, Collections.emptyList());
        }

        void complete(int code, List<String> uris, PortalActivity actToFinish) {
            if (!finished.compareAndSet(false, true)) {
                if (actToFinish != null) MAIN.post(actToFinish::finishSafely);
                return;
            }
            PICKERS.remove(pickerId, this);
            owner.activeByHandle.remove(handle, this);
            owner.dbus.cancelNotif(notifId);
            if (actToFinish != null) MAIN.post(actToFinish::finishSafely);
            owner.dbus.sendResponseAsync(handle, sender, code, uris != null ? uris : Collections.emptyList());
        }
    }

    private final PortalDbusSession dbus;
    private final File portalDir;
    private final Supplier<String> displaySource;
    private final ConcurrentHashMap<String, ActiveRequest> activeByHandle = new ConcurrentHashMap<>();

    PortalFileChooser(PortalDbusSession dbus, File portalDir, Supplier<String> displaySource) {
        this.dbus = dbus;
        this.portalDir = portalDir;
        this.displaySource = displaySource;
    }

    /** Probes the directories that portal-filechooser.sh puts on PATH. Reads the disk. */
    static boolean hasLinuxDialog(Instance inst) {
        String[] dirs = {
            MirrorLogic.nixInstanceProfilePath(SharedNixStore.safeNixId(inst.id)) + "/bin",
            inst.effectiveHome() + "/.nix-profile/bin", inst.effectiveHome() + "/.local/bin",
            "/root/.nix-profile/bin", InstanceProvisioner.RUNTIME_STATE + "/bin",
            "/nix/var/nix/profiles/default/bin", "/usr/local/bin", "/usr/bin", "/bin"
        };
        for (PortalFileChooserLogic.Backend backend : PortalFileChooserLogic.BACKEND_ORDER) {
            for (String dir : dirs) {
                File f = GuestPathResolver.resolveGuestPath(inst.rootfsDir(), dir + "/" + backend.cmdName);
                if (f != null && f.isFile()) return true;
            }
        }
        return false;
    }

    static boolean hasActivePicker() {
        return !PICKERS.isEmpty();
    }

    static boolean attachPickerActivity(int reqId, PortalActivity act) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req == null || req.finished.get() || req.cancelled) return false;
        req.activity = act;
        req.owner.dbus.cancelNotif(req.notifId);
        return !req.finished.get() && !req.cancelled;
    }

    static void onPickerResult(int reqId, int resultCode, Intent data, PortalActivity act) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req == null || !req.resultHandled.compareAndSet(false, true)) {
            if (act != null) MAIN.post(act::finishSafely);
            return;
        }
        req.owner.dbus.cancelNotif(req.notifId);
        if (req.cancelled || req.finished.get()) {
            PICKERS.remove(reqId, req);
            if (act != null) MAIN.post(act::finishSafely);
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            req.complete(1, null, act);
            return;
        }
        Thread worker = new Thread(() -> req.owner.handlePickerResult(req, data, act), "PortalIO-" + reqId);
        worker.setDaemon(true);
        worker.start();
    }

    static void onPickerActivityFinished(int reqId) {
        ActiveRequest req = PICKERS.get(reqId);
        if (req != null && !req.finished.get()) req.cancel(true);
    }

    void handleRequestClose(DbusCodec.Message m, String path) {
        ActiveRequest req = activeByHandle.get(path);
        if (req != null) {
            if (req.sender != null && !req.sender.equals(m.sender)) {
                dbus.sendError(m, "org.freedesktop.DBus.Error.AccessDenied",
                    "Request belongs to another connection");
                return;
            }
            activeByHandle.remove(path, req);
            req.cancel(false);
        }
        dbus.sendReply(m, null, null);
    }

    void handleCall(DbusCodec.Message m, String member) throws IOException {
        boolean save;
        if ("OpenFile".equals(member)) save = false;
        else if ("SaveFile".equals(member)) save = true;
        else {
            dbus.sendError(m, "org.freedesktop.DBus.Error.UnknownMethod", member);
            return;
        }
        DbusCodec.Reader r = m.bodyReader();
        r.readString(); /* parent_window */
        String title = r.readString();
        Map<String, DbusCodec.Variant> opts = r.readVarDict();
        String handle = DbusCodec.makeRequestHandle(
            m.sender, PortalDbusSession.optString(opts, "handle_token"), dbus.nextRequestSeq());
        if (activeByHandle.containsKey(handle)) {
            dbus.sendError(m, "org.freedesktop.DBus.Error.InvalidArgs", "Duplicate handle_token");
            return;
        }
        /* Never return a D-Bus error here: portal clients deadlock/cancel if OpenFile/SaveFile fails. */
        PortalFileChooserLogic.ChooserRequest chooserReq =
            PortalFileChooserLogic.ChooserRequest.fromDbusCall(save, title, opts);
        int pickerId = PICKER_SEQ.getAndIncrement();
        String notifTitle = (title != null && !title.isEmpty()) ? title : I18n.t(S.portal_select_file);
        ActiveRequest req = new ActiveRequest(this, pickerId, handle, m.sender,
            PortalDbusSession.nextNotifId(), notifTitle, buildSafIntent(chooserReq, opts));
        activeByHandle.put(handle, req);
        dbus.sendReplyObjectPath(m, handle);

        if (chooserReq.requiresLinuxDialog() || PortalBridge.shouldUseNativeFileChooser(dbus.ctx)) {
            Thread nativeWorker = new Thread(() -> runNativeChooser(req, chooserReq), "PortalNative-" + pickerId);
            nativeWorker.setDaemon(true);
            nativeWorker.start();
        } else {
            launchAndroidSaf(req);
        }
    }

    private static Intent buildSafIntent(PortalFileChooserLogic.ChooserRequest chooserReq,
                                         Map<String, DbusCodec.Variant> opts) {
        Intent saf = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        saf.addCategory(Intent.CATEGORY_OPENABLE);
        saf.setType("*/*");
        if (chooserReq.multiple) saf.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        String[] mimes = DbusCodec.extractMimeFilters(opts, PortalFileChooser::mimeFromExt);
        if (mimes != null) saf.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
        return saf;
    }

    private void launchAndroidSaf(ActiveRequest req) {
        if (req.finished.get() || req.cancelled || dbus.isClosed()) return;
        PICKERS.put(req.pickerId, req);
        if (req.finished.get() || req.cancelled || dbus.isClosed()) {
            PICKERS.remove(req.pickerId, req);
            return;
        }
        MAIN.post(() -> {
            if (req.finished.get() || req.cancelled || dbus.isClosed()) {
                PICKERS.remove(req.pickerId, req);
                return;
            }
            Intent actIntent = new Intent(dbus.ctx, PortalActivity.class);
            actIntent.putExtra(PortalActivity.EXTRA_REQ_ID, req.pickerId);
            actIntent.putExtra(PortalActivity.EXTRA_SAF_INTENT, req.safIntent);
            Activity fg = WaylandServer.foregroundActivity();
            if (fg != null && !fg.isFinishing()) {
                try {
                    fg.startActivity(actIntent);
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "PortalActivity launch failed: " + t.getMessage());
                }
            }
            actIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            dbus.postPortalNotif(req.notifId, req.notifTitle, I18n.t(S.portal_tap_file_picker), actIntent);
        });
    }

    private void runNativeChooser(ActiveRequest req, PortalFileChooserLogic.ChooserRequest chooserReq) {
        if (req.finished.get() || req.cancelled || dbus.isClosed()) return;
        boolean anyBackendInstalled = false;
        int lastErrorCode = PortalFileChooserLogic.EXIT_NOT_FOUND;

        for (PortalFileChooserLogic.Backend backend : PortalFileChooserLogic.BACKEND_ORDER) {
            if (req.finished.get() || req.cancelled || dbus.isClosed()) return;
            PortalFileChooserLogic.NativeResult res = runSingleBackend(req, chooserReq, backend);
            if (res == null) return; /* cancelled or closed */
            switch (res.kind) {
                case SELECTED:
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                        "Native FileChooser (" + backend.cmdName + ") selected " + res.uris.size() + " path(s)");
                    req.complete(0, res.uris, null);
                    return;
                case CANCELLED:
                    req.complete(1, Collections.emptyList(), null);
                    return;
                case NOT_INSTALLED:
                    break;
                case ERROR:
                default:
                    anyBackendInstalled = true;
                    lastErrorCode = res.exitCode;
                    String msg = "Native FileChooser (" + backend.cmdName + ") failed (code=" + res.exitCode + ")"
                        + (res.stderrSummary.isEmpty() ? "" : (": " + res.stderrSummary));
                    Log.w(TAG, msg);
                    AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", msg);
                    break;
            }
            if (!PortalFileChooserLogic.shouldTryNextBackend(res.kind)) return;
        }

        if (req.finished.get() || req.cancelled || dbus.isClosed()) return;
        String reason = anyBackendInstalled
            ? "All native FileChooser backends failed (last code=" + lastErrorCode + ")"
            : "Neither zenity nor kdialog is installed";
        if (chooserReq.requiresLinuxDialog()) {
            AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal", reason);
            String msg = I18n.t(anyBackendInstalled ? S.portal_linux_dialog_failed : S.portal_linux_dialog_missing);
            MAIN.post(() -> Toast.makeText(dbus.ctx, msg, Toast.LENGTH_LONG).show());
            req.complete(2, null, null);
            return;
        }
        AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
            reason + "; falling back to Android SAF");
        if (!anyBackendInstalled) maybeShowMissingChooserToast();
        launchAndroidSaf(req);
    }

    private PortalFileChooserLogic.NativeResult runSingleBackend(
            ActiveRequest req, PortalFileChooserLogic.ChooserRequest chooserReq,
            PortalFileChooserLogic.Backend backend) {
        if (req.finished.get() || req.cancelled || dbus.isClosed()) return null;
        portalDir.mkdirs();
        File outFile = new File(portalDir, "native-" + req.pickerId + "-" + backend.cmdName + ".out");
        PosixFs.removeIfFileOrSymlink(outFile);
        String outGuestPath = GUEST_PORTAL_DIR + "/" + outFile.getName();

        String script;
        try {
            script = PortalFileChooserLogic.buildBackendScript(
                backend, chooserReq, dbus.homeDir, dbus.nixProfileDir, outGuestPath);
        } catch (Throwable t) {
            return new PortalFileChooserLogic.NativeResult(
                PortalFileChooserLogic.ResultKind.ERROR, Collections.emptyList(), Collections.emptyList(),
                -1, String.valueOf(t.getMessage()));
        }
        if (req.finished.get() || req.cancelled || dbus.isClosed()) return null;

        GuestScriptSync.ensureGuestScriptsSynced(dbus.ctx, new File(dbus.rootfsPath));

        /* Always invoke POSIX /bin/sh (never user's login shell like zsh/fish). */
        GuestLaunchSpec spec = new GuestLaunchSpec(dbus.rootfsPath, "/bin/sh", dbus.binds,
            dbus.fakeRoot, dbus.username, false, displaySource);
        GuestProcessLauncher.SpawnedProcess proc = GuestProcessLauncher.spawnUnmanagedPipe(dbus.ctx, spec, script);
        if (proc == null) {
            PosixFs.removeIfFileOrSymlink(outFile);
            return new PortalFileChooserLogic.NativeResult(
                PortalFileChooserLogic.ResultKind.ERROR, Collections.emptyList(), Collections.emptyList(),
                -1, "spawnPipe failed");
        }

        int pipeFd = proc.fd;
        int pid = proc.pid;
        NativeProc nativeProc = new NativeProc(pid);
        if (!req.attachNativeProc(nativeProc)) {
            ReliabilityMonitor.markUserKilledPid(pid);
            PtyBridge.killGroup(pid, true);
            PtyBridge.closeFd(pipeFd);
            PosixFs.removeIfFileOrSymlink(outFile);
            return null;
        }

        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream(512);
        int exitCode;
        String rawOut = "";
        try {
            byte[] buf = new byte[2048];
            int n;
            while ((n = PtyBridge.readFd(pipeFd, buf)) > 0) {
                int remain = MAX_NATIVE_STDERR_BYTES - stderrBuf.size();
                if (remain > 0) stderrBuf.write(buf, 0, Math.min(n, remain));
            }
        } finally {
            PtyBridge.closeFd(pipeFd);
            req.clearNativeProc(nativeProc);
            /* Hold zombie unreaped until any in-flight killGroup(pid, false) finishes to avoid PID-reuse SIGKILL. */
            nativeProc.gate.awaitKillAndMarkReaping();
            long detailed = PtyBridge.waitPidDetailed(pid);
            exitCode = PtyBridge.exitCodeOf(detailed);
            if (exitCode == 0 && !req.cancelled && !dbus.isClosed()) {
                rawOut = readNativeOutputFile(outFile);
            }
            PosixFs.removeIfFileOrSymlink(outFile);
        }

        if (req.cancelled || req.finished.get() || dbus.isClosed()) return null;

        String stderrText = new String(stderrBuf.toByteArray(), StandardCharsets.UTF_8);
        return PortalFileChooserLogic.classifyResult(exitCode, rawOut, stderrText, chooserReq.multiple);
    }

    private void maybeShowMissingChooserToast() {
        long now = SystemClock.elapsedRealtime();
        long prev = LAST_MISSING_CHOOSER_TOAST_MS.get();
        if ((prev == Long.MIN_VALUE || now - prev >= MISSING_CHOOSER_TOAST_COOLDOWN_MS)
                && LAST_MISSING_CHOOSER_TOAST_MS.compareAndSet(prev, now)) {
            MAIN.post(() -> Toast.makeText(dbus.ctx,
                I18n.t(S.portal_native_chooser_missing), Toast.LENGTH_LONG).show());
        }
    }

    private static String readNativeOutputFile(File outFile) {
        if (outFile == null) return "";
        FileDescriptor fd = null;
        try {
            fd = Os.open(outFile.getPath(),
                OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L) return "";
            int cap = (int) Math.min(st.st_size, MAX_NATIVE_OUTPUT_BYTES);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(cap, 4096));
            byte[] buf = new byte[4096];
            while (baos.size() < MAX_NATIVE_OUTPUT_BYTES) {
                int want = Math.min(buf.length, MAX_NATIVE_OUTPUT_BYTES - baos.size());
                int n;
                try {
                    n = Os.read(fd, buf, 0, want);
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EINTR) continue;
                    throw e;
                }
                if (n <= 0) break;
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) {
                Log.w(TAG, "Failed to read native FileChooser output: " + e.getMessage());
            }
            return "";
        } catch (Throwable t) {
            Log.w(TAG, "Failed to read native FileChooser output: " + t.getMessage());
            return "";
        } finally {
            if (fd != null) {
                try { Os.close(fd); } catch (Throwable ignored) {}
            }
        }
    }

    void cancelAllPending() {
        for (ActiveRequest r : new ArrayList<>(activeByHandle.values())) {
            r.cancel(false);
        }
        activeByHandle.clear();
    }

    private void handlePickerResult(ActiveRequest req, Intent data, PortalActivity act) {
        try {
            List<Uri> picked = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) picked.add(u);
                }
            } else if (data.getData() != null) {
                picked.add(data.getData());
            }
            if (picked.isEmpty()) { req.complete(1, null, act); return; }

            File stageDir = new File(portalDir, Integer.toString(req.pickerId));
            List<String> fileUris = new ArrayList<>(picked.size());
            int stagedCount = 0;
            for (Uri u : picked) {
                if (req.cancelled || dbus.isClosed()) {
                    PosixFs.deleteRecursive(stageDir);
                    req.complete(1, null, act);
                    return;
                }
                String direct = SafPathResolver.resolveDirectGuestPath(
                    dbus.ctx, dbus.instanceId, u, dbus.binds);
                if (direct != null) {
                    fileUris.add(DbusCodec.fileUri(direct));
                    continue;
                }
                stageDir.mkdirs();
                String base = SafPathResolver.querySanitizedDisplayName(
                    dbus.ctx.getContentResolver(), u, "file-" + (++stagedCount));
                File dest = SafPathResolver.uniqueChild(stageDir, base);
                if (!copyFromUri(u, dest, req)) {
                    PosixFs.deleteRecursive(stageDir);
                    req.complete(req.cancelled ? 1 : 2, null, act);
                    return;
                }
                Os.chmod(dest.getPath(), 0444);
                fileUris.add(DbusCodec.fileUri(GUEST_PORTAL_DIR + "/" + req.pickerId + "/" + dest.getName()));
            }
            if (stagedCount > 0) {
                Os.chmod(stageDir.getPath(), 0555);
                AppLogStore.append(dbus.instanceId, AppLogStore.CAT_EVENT, "portal",
                    "FileChooser staged " + stagedCount + " read-only SAF cop"
                        + (stagedCount == 1 ? "y" : "ies"));
                MAIN.post(() -> Toast.makeText(dbus.ctx,
                    I18n.t(S.portal_readonly_copy_hint), Toast.LENGTH_LONG).show());
            }
            req.complete(0, fileUris, act);
        } catch (Throwable t) {
            Log.w(TAG, "FileChooser handling failed: " + t.getMessage());
            req.complete(2, null, act);
        }
    }

    private boolean copyFromUri(Uri uri, File dest, ActiveRequest req) {
        try (InputStream in = dbus.ctx.getContentResolver().openInputStream(uri);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dest), 65536)) {
            if (in == null) return false;
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (req.cancelled || dbus.isClosed()) return false;
                out.write(buf, 0, n);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "SAF copy failed: " + t.getMessage());
            return false;
        }
    }

    private static String mimeFromExt(String ext) {
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
    }
}
