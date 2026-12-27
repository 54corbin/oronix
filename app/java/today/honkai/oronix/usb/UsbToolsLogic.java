package today.honkai.oronix.usb;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM constants, static arm64 ELF64 binary validator, cache directory planner,
 * bind spec formatters, and effective per-instance USB enablement helpers for
 * companion-embedded {@code oronix-usb-tools} and {@code vtty-daemon}.
 *
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class UsbToolsLogic {
    public static final String ASSET_REL_PATH = "assets/bin/arm64-v8a/oronix-usb-tools";
    public static final String GUEST_TOOLS_DIR = "/run/oronix/usb-tools";
    public static final String GUEST_VTTY_DIR = "/run/oronix/vtty";
    public static final String TOOL_BIN_NAME = "oronix-usb-tools";
    public static final String[] APPLET_LINKS = {
        "oronix-usb",
        "oronix-usb-serial",
        "oronix-usb-flash"
    };
    public static final String VTTY_DAEMON_GUEST_BIN = GUEST_TOOLS_DIR + "/oronix-usb-serial";

    /** Generous anti-zip-bomb safety cap (4 MiB) for extracting companion-embedded tools. */
    public static final int MAX_ASSET_BYTES = 4 * 1024 * 1024;

    static final int ELFCLASS64 = 2;
    static final int ELFDATA2LSB = 1;
    static final int ET_EXEC = 2;
    static final int ET_DYN = 3;
    static final int EM_AARCH64 = 183;
    static final int PT_LOAD = 1;
    static final int PT_DYNAMIC = 2;
    static final int PT_INTERP = 3;
    static final long DT_NULL = 0L;
    static final long DT_NEEDED = 1L;
    static final int ELF64_EHDR_SIZE = 64;
    static final int ELF64_PHDR_SIZE = 56;
    static final int ELF64_DYN_SIZE = 16;

    private UsbToolsLogic() {}

    /**
     * Validates that {@code data} is a static little-endian 64-bit ARM64 ELF executable
     * ({@code ET_DYN} or {@code ET_EXEC}, {@code EM_AARCH64}, bounded program header table,
     * at least one bounded {@code PT_LOAD}, zero {@code PT_INTERP}, zero {@code DT_NEEDED},
     * and {@code <= MAX_ASSET_BYTES}).
     */
    public static boolean validateStaticArm64Elf(byte[] data) {
        return validateStaticArm64ElfReason(data) == null;
    }

    /**
     * Returns {@code null} when {@code data} passes static arm64 ELF64 validation,
     * or a concise diagnostic error message on failure.
     */
    public static String validateStaticArm64ElfReason(byte[] data) {
        if (data == null) {
            return "ELF buffer is null";
        }
        int len = data.length;
        if (len < ELF64_EHDR_SIZE) {
            return "ELF truncated (" + len + " < " + ELF64_EHDR_SIZE + " bytes)";
        }
        if (len > MAX_ASSET_BYTES) {
            return "ELF exceeds max size (" + len + " > " + MAX_ASSET_BYTES + " bytes)";
        }
        if (data[0] != 0x7f || data[1] != 'E' || data[2] != 'L' || data[3] != 'F') {
            return "Invalid ELF magic";
        }
        int eiClass = data[4] & 0xFF;
        if (eiClass != ELFCLASS64) {
            return "Expected ELFCLASS64 (" + ELFCLASS64 + "), got " + eiClass;
        }
        int eiData = data[5] & 0xFF;
        if (eiData != ELFDATA2LSB) {
            return "Expected ELFDATA2LSB (" + ELFDATA2LSB + "), got " + eiData;
        }

        int eType = u16le(data, 16);
        if (eType != ET_DYN && eType != ET_EXEC) {
            return "Expected ET_DYN/ET_EXEC, got e_type=" + eType;
        }
        int eMachine = u16le(data, 18);
        if (eMachine != EM_AARCH64) {
            return "Expected EM_AARCH64 (" + EM_AARCH64 + "), got e_machine=" + eMachine;
        }

        long ePhoff = i64le(data, 32);
        int ePhentsize = u16le(data, 54);
        int ePhnum = u16le(data, 56);
        if (ePhnum <= 0 || ePhnum == 0xFFFF) {
            return "Invalid program header count: " + ePhnum;
        }
        if (ePhentsize < ELF64_PHDR_SIZE) {
            return "Invalid program header entry size: " + ePhentsize;
        }
        if (ePhoff < ELF64_EHDR_SIZE || ePhoff > len) {
            return "Program header table offset out of bounds: " + ePhoff;
        }
        long phTableBytes = (long) ePhnum * (long) ePhentsize;
        if (phTableBytes <= 0L || phTableBytes > (long) len - ePhoff) {
            return "Program header table extends past EOF";
        }

        int ptLoadCount = 0;
        for (int i = 0; i < ePhnum; i++) {
            int phOff = (int) (ePhoff + (long) i * (long) ePhentsize);
            int pType = i32le(data, phOff);
            long pOffset = i64le(data, phOff + 8);
            long pFilesz = i64le(data, phOff + 32);
            long pMemsz = i64le(data, phOff + 40);

            if (pType == PT_INTERP) {
                return "Forbidden PT_INTERP segment in static binary";
            }
            if (pType == PT_LOAD) {
                if (pOffset < 0L || pFilesz < 0L || pOffset > len || pFilesz > (long) len - pOffset) {
                    return "PT_LOAD[" + i + "] extends past EOF";
                }
                if (Long.compareUnsigned(pMemsz, pFilesz) < 0) {
                    return "PT_LOAD[" + i + "] has p_memsz < p_filesz";
                }
                ptLoadCount++;
            } else if (pType == PT_DYNAMIC) {
                if (pOffset < 0L || pFilesz < 0L || pOffset > len || pFilesz > (long) len - pOffset) {
                    return "PT_DYNAMIC extends past EOF";
                }
                long dynCount = pFilesz / ELF64_DYN_SIZE;
                for (long d = 0L; d < dynCount; d++) {
                    int dOff = (int) (pOffset + d * ELF64_DYN_SIZE);
                    long dTag = i64le(data, dOff);
                    if (dTag == DT_NULL) {
                        break;
                    }
                    if (dTag == DT_NEEDED) {
                        return "Forbidden DT_NEEDED entry in static binary";
                    }
                }
            }
        }
        if (ptLoadCount == 0) {
            return "ELF contains no PT_LOAD segments";
        }
        return null;
    }

    /** Formats the deterministic per-version cache directory name {@code <versionCode>-<lastUpdateTime>}. */
    public static String cacheDirName(long versionCode, long lastUpdateTime) {
        if (versionCode < 0L || lastUpdateTime < 0L) {
            throw new IllegalArgumentException(
                "versionCode and lastUpdateTime must be non-negative: "
                    + versionCode + ", " + lastUpdateTime);
        }
        return versionCode + "-" + lastUpdateTime;
    }

    /** Returns {@code true} if {@code name} is a safe single-segment cache child name. */
    public static boolean isSafeCacheEntryName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128) return false;
        if (".".equals(name) || "..".equals(name)) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0') return false;
        }
        return true;
    }

    /** Plans stale cache child names to delete, keeping {@code keepName}. */
    public static List<String> planStaleCacheRemovals(Collection<String> existingNames, String keepName) {
        return planStaleCacheRemovals(existingNames, keepName, Collections.emptySet());
    }

    /**
     * Plans stale cache child names to delete, keeping {@code keepName} and any directory name
     * still actively bind-mounted by running instances ({@code activeNames}).
     */
    public static List<String> planStaleCacheRemovals(
            Collection<String> existingNames,
            String keepName,
            Set<String> activeNames) {
        if (existingNames == null || existingNames.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> keepSet = new HashSet<>();
        if (keepName != null && !keepName.isEmpty()) {
            keepSet.add(keepName);
        }
        if (activeNames != null) {
            for (String active : activeNames) {
                if (active != null && !active.isEmpty()) {
                    keepSet.add(active);
                }
            }
        }
        Set<String> seen = new HashSet<>();
        List<String> removals = new ArrayList<>();
        for (String name : existingNames) {
            if (!isSafeCacheEntryName(name)) continue;
            if (keepSet.contains(name)) continue;
            if (seen.add(name)) {
                removals.add(name);
            }
        }
        if (removals.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.sort(removals);
        return Collections.unmodifiableList(removals);
    }

    /** Returns {@code true} iff both the global USB Bridge master switch and the instance switch are ON. */
    public static boolean isUsbEffectivelyEnabled(boolean globalEnabled, boolean instanceEnabled) {
        return globalEnabled && instanceEnabled;
    }

    /** Returns {@code true} iff {@code vtty-daemon} and {@code /run/oronix/vtty} should activate for an instance. */
    public static boolean shouldStartVtty(boolean effectiveUsb, boolean hasUsbTools, boolean hasRuntimeDir) {
        return effectiveUsb && hasUsbTools && hasRuntimeDir;
    }

    /** Formats the read-only bind spec {@code <hostDir>:/run/oronix/usb-tools:ro}, or {@code null} if invalid. */
    public static String buildUsbToolsBindSpec(String hostDir) {
        String norm = normalizeSafeHostDir(hostDir);
        return norm != null ? (norm + ":" + GUEST_TOOLS_DIR + ":ro") : null;
    }

    /** Formats the bind spec {@code <hostDir>:/run/oronix/vtty}, or {@code null} if invalid. */
    public static String buildVttyBindSpec(String hostDir) {
        String norm = normalizeSafeHostDir(hostDir);
        return norm != null ? (norm + ":" + GUEST_VTTY_DIR) : null;
    }

    /** Builds the POSIX shell command used by {@code VttySupervisor} to launch {@code vtty-daemon}. */
    public static String buildVttyDaemonCommand() {
        return "unset LD_PRELOAD; export ORONIX_DISABLE_ZINK_SHIM=1; exec '"
            + VTTY_DAEMON_GUEST_BIN + "' --vtty-daemon '" + GUEST_VTTY_DIR + "'";
    }

    private static String normalizeSafeHostDir(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() < 2 || !s.startsWith("/")) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ':' || c == '\n' || c == '\r' || c == '\0') return null;
        }
        int end = s.length();
        while (end > 1 && s.charAt(end - 1) == '/') end--;
        if (end <= 1) return null;
        return s.substring(0, end);
    }

    private static int u16le(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int i32le(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static long i64le(byte[] b, int off) {
        long lo = i32le(b, off) & 0xFFFFFFFFL;
        long hi = i32le(b, off + 4) & 0xFFFFFFFFL;
        return lo | (hi << 32);
    }
}
