package today.honkai.oronix.platform;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.system.StructUtsname;
import java.io.File;
import java.io.FileInputStream;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.MirrorLogic;

public final class RuntimeAbiProbe {
    private static volatile MirrorLogic.RuntimeAbiStatus cachedRuntimeAbi;

    private RuntimeAbiProbe() {}

    private static String hostKernelMachine() {
        try {
            StructUtsname uts = Os.uname();
            return (uts != null && uts.machine != null) ? uts.machine : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int readPackagedJanuxElfMachine(Context ctx) {
        if (ctx == null) return MirrorLogic.ELF_MACHINE_UNCHECKED;
        try {
            File f = JanuxBinary.file(ctx);
            if (f == null || !f.isFile()) return MirrorLogic.ELF_MACHINE_INVALID;
            byte[] head = new byte[24];
            int got = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                while (got < head.length) {
                    int r = in.read(head, got, head.length - got);
                    if (r <= 0) break;
                    got += r;
                }
            }
            return MirrorLogic.readElf64Machine(head, got);
        } catch (Throwable ignored) {
            return MirrorLogic.ELF_MACHINE_INVALID;
        }
    }

    /**
     * Evaluates host kernel architecture, 64-bit userland support, and packaged libjanux.so ELF
     * architecture. Pass a non-null {@code ctx} whenever available to detect ARM-translated x86_64
     * emulators and missing libjanux.so installs.
     */
    public static MirrorLogic.RuntimeAbiStatus runtimeAbiStatus(Context ctx) {
        MirrorLogic.RuntimeAbiStatus cached = cachedRuntimeAbi;
        if (cached != null) return cached;
        String kMach = hostKernelMachine();
        if (ctx == null) {
            return MirrorLogic.evaluateRuntimeAbi(kMach, MirrorLogic.ELF_MACHINE_UNCHECKED,
                Build.SUPPORTED_64_BIT_ABIS, Build.SUPPORTED_ABIS);
        }
        int elfMachine = readPackagedJanuxElfMachine(ctx);
        MirrorLogic.RuntimeAbiStatus st = MirrorLogic.evaluateRuntimeAbi(kMach, elfMachine,
            Build.SUPPORTED_64_BIT_ABIS, Build.SUPPORTED_ABIS);
        cachedRuntimeAbi = st;
        return st;
    }

    public static String deviceAbi() {
        return runtimeAbiStatus(null).effectiveAbi;
    }

    public static boolean isSupportedAbi(Context ctx) {
        return runtimeAbiStatus(ctx).isSupported();
    }

    public static String unsupportedAbiMessage(Context ctx) {
        MirrorLogic.RuntimeAbiStatus st = runtimeAbiStatus(ctx);
        if (st.status == MirrorLogic.ABI_TRANSLATED_MISMATCH) {
            String host = !st.kernelAbi.isEmpty() ? st.kernelAbi : st.effectiveAbi;
            return I18n.t(S.distro_err_abi_translated_mismatch, host, st.packagedJanuxAbi);
        }
        if (st.status == MirrorLogic.ABI_MISSING_JANUX) {
            return I18n.t(S.distro_err_abi_missing_janux, st.effectiveAbi);
        }
        return I18n.t(S.distro_err_unsupported_abi, st.effectiveAbi);
    }
}
