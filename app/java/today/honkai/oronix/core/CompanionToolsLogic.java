package today.honkai.oronix.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Shared validation, cache planning and bind formatting for companion tools. */
public final class CompanionToolsLogic {
    public static final int MAX_ASSET_BYTES = 4 * 1024 * 1024;

    public static final class Spec {
        public final String companionPackage;
        public final String cacheSubdir;
        public final String assetRelPath;
        public final String toolBinName;
        public final int maxAssetBytes;
        public final String logSource;

        public Spec(String companionPackage, String cacheSubdir, String assetRelPath,
                    String toolBinName, int maxAssetBytes, String logSource) {
            if (!isSafeCacheEntryName(cacheSubdir) || !isSafeCacheEntryName(toolBinName)) {
                throw new IllegalArgumentException("Invalid companion cache or binary name");
            }
            if (maxAssetBytes <= 0) throw new IllegalArgumentException("Invalid asset size limit");
            this.companionPackage = companionPackage;
            this.cacheSubdir = cacheSubdir;
            this.assetRelPath = assetRelPath;
            this.toolBinName = toolBinName;
            this.maxAssetBytes = maxAssetBytes;
            this.logSource = logSource;
        }
    }

    private static final int ELFCLASS64 = 2;
    private static final int ELFDATA2LSB = 1;
    private static final int ET_EXEC = 2;
    private static final int ET_DYN = 3;
    private static final int EM_AARCH64 = 183;
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final int PT_INTERP = 3;
    private static final long DT_NULL = 0L;
    private static final long DT_NEEDED = 1L;
    private static final int ELF64_EHDR_SIZE = 64;
    private static final int ELF64_PHDR_SIZE = 56;
    private static final int ELF64_DYN_SIZE = 16;

    private CompanionToolsLogic() {}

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
        return validateStaticArm64ElfReason(data, MAX_ASSET_BYTES);
    }

    public static String validateStaticArm64ElfReason(byte[] data, int maxBytes) {
        if (data == null) {
            return "ELF buffer is null";
        }
        int len = data.length;
        if (len < ELF64_EHDR_SIZE) {
            return "ELF truncated (" + len + " < " + ELF64_EHDR_SIZE + " bytes)";
        }
        if (len > maxBytes) {
            return "ELF exceeds max size (" + len + " > " + maxBytes + " bytes)";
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

        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int eType = buf.getShort(16) & 0xFFFF;
        if (eType != ET_DYN && eType != ET_EXEC) {
            return "Expected ET_DYN/ET_EXEC, got e_type=" + eType;
        }
        int eMachine = buf.getShort(18) & 0xFFFF;
        if (eMachine != EM_AARCH64) {
            return "Expected EM_AARCH64 (" + EM_AARCH64 + "), got e_machine=" + eMachine;
        }

        long ePhoff = buf.getLong(32);
        int ePhentsize = buf.getShort(54) & 0xFFFF;
        int ePhnum = buf.getShort(56) & 0xFFFF;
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
            int pType = buf.getInt(phOff);
            long pOffset = buf.getLong(phOff + 8);
            long pFilesz = buf.getLong(phOff + 32);
            long pMemsz = buf.getLong(phOff + 40);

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
                    long dTag = buf.getLong(dOff);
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

    /** Appends the optional suffix verbatim, including any leading separator. */
    public static String cacheDirName(long versionCode, long lastUpdateTime, String suffix) {
        if (versionCode < 0L || lastUpdateTime < 0L) {
            throw new IllegalArgumentException(
                "versionCode and lastUpdateTime must be non-negative: "
                    + versionCode + ", " + lastUpdateTime);
        }
        String name = versionCode + "-" + lastUpdateTime + (suffix == null ? "" : suffix);
        if (!isSafeCacheEntryName(name)) throw new IllegalArgumentException("Invalid cache suffix");
        return name;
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
        Set<String> removals = new TreeSet<>();
        for (String name : existingNames) {
            if (!isSafeCacheEntryName(name) || name.equals(keepName)) continue;
            if (activeNames != null && activeNames.contains(name)) continue;
            removals.add(name);
        }
        return Collections.unmodifiableList(new ArrayList<>(removals));
    }

    public static String normalizeSafeHostDir(String raw) {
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

    /** Formats a Janux directory bind, or returns null for an invalid path. */
    public static String buildBindSpec(String hostDir, String guestPath, boolean readOnly) {
        String host = normalizeSafeHostDir(hostDir);
        String guest = normalizeSafeHostDir(guestPath);
        if (host == null || guest == null) return null;
        return host + ":" + guest + (readOnly ? ":ro" : "");
    }
}
