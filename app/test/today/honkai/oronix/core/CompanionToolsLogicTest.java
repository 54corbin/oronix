package today.honkai.oronix.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

public final class CompanionToolsLogicTest {
    private static final int LOAD = 64;
    private static final int DYNAMIC = LOAD + 56;
    private static final int TAGS = DYNAMIC + 56;
    private static final int SIZE = TAGS + 3 * 16;
    private static int passed;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    /** Static PIE with a file-sized PT_LOAD and space for three Elf64_Dyn entries. */
    private static ByteBuffer staticPie() {
        ByteBuffer b = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[]{0x7f, 'E', 'L', 'F', 2, 1, 1});
        b.putShort(16, (short) 3);   // ET_DYN
        b.putShort(18, (short) 183); // EM_AARCH64
        b.putInt(20, 1);
        b.putLong(32, LOAD);
        b.putShort(52, (short) 64);
        b.putShort(54, (short) 56);
        b.putShort(56, (short) 2);
        b.putInt(LOAD, 1);
        b.putLong(LOAD + 32, SIZE);
        b.putLong(LOAD + 40, SIZE);
        b.putInt(DYNAMIC, 2);
        b.putLong(DYNAMIC + 8, TAGS);
        b.putLong(DYNAMIC + 32, SIZE - TAGS);
        b.putLong(DYNAMIC + 40, SIZE - TAGS);
        b.putLong(TAGS, 7); // DT_RELA, followed by DT_NULL
        return b;
    }

    private static void reject(byte[] data, String reason) {
        String actual = CompanionToolsLogic.validateStaticArm64ElfReason(data);
        check(!CompanionToolsLogic.validateStaticArm64Elf(data) && actual != null && actual.contains(reason),
            "expected rejection for " + reason + ", got " + actual);
    }

    private static void testElfHeaders() {
        byte[] pie = staticPie().array();
        check(CompanionToolsLogic.validateStaticArm64Elf(pie), "static PIE");
        byte[] exec = staticPie().putShort(16, (short) 2).putShort(56, (short) 1).array();
        check(CompanionToolsLogic.validateStaticArm64Elf(exec), "ET_EXEC without PT_DYNAMIC");
        check(CompanionToolsLogic.validateStaticArm64Elf(staticPie().putInt(DYNAMIC, 4).array()),
            "unrelated PT_NOTE is allowed");
        check(CompanionToolsLogic.validateStaticArm64Elf(
            staticPie().putShort(56, (short) 1).putShort(54, (short) 64).array()), "larger phdr stride");
        reject(null, "null");
        reject(new byte[0], "truncated");
        reject(new byte[63], "truncated");
        for (int i = 0; i < 4; i++) reject(staticPie().put(i, (byte) 0).array(), "magic");
        reject(staticPie().put(4, (byte) 1).array(), "ELFCLASS64");
        reject(staticPie().put(5, (byte) 2).array(), "ELFDATA2LSB");
        reject(staticPie().putShort(16, (short) 1).array(), "ET_DYN/ET_EXEC");
        reject(staticPie().putShort(18, (short) 62).array(), "EM_AARCH64");
        reject(staticPie().putShort(56, (short) 0).array(), "header count");
        reject(staticPie().putShort(56, (short) 0xffff).array(), "header count");
        reject(staticPie().putShort(54, (short) 55).array(), "header entry size");
        for (long off : new long[]{-1, 63, SIZE + 1, Long.MAX_VALUE}) {
            reject(staticPie().putLong(32, off).array(), "table offset");
        }
        reject(staticPie().putLong(32, SIZE - 111).array(), "table extends past EOF");
        reject(staticPie().putShort(54, (short) 0xffff).putShort(56, (short) 0xfffe).array(),
            "table extends past EOF");

        int cap = CompanionToolsLogic.MAX_ASSET_BYTES;
        check(cap == 4 * 1024 * 1024, "default 4 MiB limit");
        check(CompanionToolsLogic.validateStaticArm64Elf(Arrays.copyOf(exec, cap)), "exact default limit");
        byte[] oversized = Arrays.copyOf(exec, cap + 1);
        reject(oversized, "exceeds max size");
        check(CompanionToolsLogic.validateStaticArm64ElfReason(oversized, cap + 1) == null,
            "larger custom limit");
        check(CompanionToolsLogic.validateStaticArm64ElfReason(pie, SIZE) == null, "exact custom limit");
        check(CompanionToolsLogic.validateStaticArm64ElfReason(pie, SIZE - 1)
            .contains("exceeds max size"), "smaller custom limit");
    }

    private static void testElfSegments() {
        reject(staticPie().putInt(DYNAMIC, 3).array(), "PT_INTERP");
        reject(staticPie().putInt(LOAD, 4).array(), "no PT_LOAD");
        reject(staticPie().putLong(LOAD + 40, SIZE - 1).array(), "p_memsz < p_filesz");
        check(CompanionToolsLogic.validateStaticArm64Elf(staticPie().putLong(LOAD + 40, -1L).array()),
            "p_memsz comparison is unsigned");
        for (int segment : new int[]{LOAD, DYNAMIC}) {
            String reason = segment == LOAD ? "PT_LOAD[0] extends past EOF" : "PT_DYNAMIC extends past EOF";
            for (long invalid : new long[]{-1L, SIZE + 1L, Long.MAX_VALUE}) {
                reject(staticPie().putLong(segment + 8, invalid).array(), reason);
                reject(staticPie().putLong(segment + 32, invalid).array(), reason);
            }
            reject(staticPie().putLong(segment + 8, 1).putLong(segment + 32, SIZE).array(), reason);
        }
        reject(staticPie().putLong(TAGS, 1).array(), "DT_NEEDED");
        reject(staticPie().putLong(TAGS + 16, 1).array(), "DT_NEEDED");
        check(CompanionToolsLogic.validateStaticArm64Elf(staticPie().putLong(TAGS + 32, 1).array()),
            "DT_NEEDED after DT_NULL is ignored");
        check(CompanionToolsLogic.validateStaticArm64Elf(
            staticPie().putLong(DYNAMIC + 32, 16).putLong(TAGS + 16, 1).array()),
            "DT_NEEDED outside PT_DYNAMIC is ignored");
    }

    private static void expectInvalid(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError("FAIL: " + message);
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static void testCache() {
        check("0-0".equals(CompanionToolsLogic.cacheDirName(0, 0, null)), "null suffix");
        check("1-2".equals(CompanionToolsLogic.cacheDirName(1, 2, "")), "empty suffix");
        check("1-2-t1".equals(CompanionToolsLogic.cacheDirName(1, 2, "-t1")), "literal suffix");
        expectInvalid(() -> CompanionToolsLogic.cacheDirName(-1, 0, ""), "negative version");
        expectInvalid(() -> CompanionToolsLogic.cacheDirName(1, -1, "-t0"), "negative timestamp");
        expectInvalid(() -> CompanionToolsLogic.cacheDirName(1, 2, "/../bin"), "unsafe suffix");
        expectInvalid(() -> new CompanionToolsLogic.Spec("pkg", "..", "asset", "bin", 1, "src"),
            "unsafe cache subdir");
        expectInvalid(() -> new CompanionToolsLogic.Spec("pkg", "cache", "asset", "a/b", 1, "src"),
            "unsafe binary name");
        expectInvalid(() -> new CompanionToolsLogic.Spec("pkg", "cache", "asset", "bin", 0, "src"),
            "nonpositive size limit");

        for (String name : new String[]{null, "", ".", "..", "a/b", "a\\b", "a\0b", "a".repeat(129)}) {
            check(!CompanionToolsLogic.isSafeCacheEntryName(name), "unsafe cache name " + name);
        }
        check(CompanionToolsLogic.isSafeCacheEntryName("a".repeat(128)), "max name length");
        check(CompanionToolsLogic.isSafeCacheEntryName(".staging-1"), "staging dir");
        List<String> names = Arrays.asList("2-3-t0", "1-2", ".staging-1", "2-3-t1", "1-2", null,
            "", "bad/path", ".", "..", "old", "3-4");
        List<String> removals = CompanionToolsLogic.planStaleCacheRemovals(
            names, "2-3-t1", Set.of("2-3-t0", "3-4"));
        check(removals.equals(List.of(".staging-1", "1-2", "old")),
            "sorted unique stale names exclude current, active and unsafe entries");
        try {
            removals.add("extra");
            throw new AssertionError("mutable removal plan");
        } catch (UnsupportedOperationException expected) {
            passed++;
        }
        check(CompanionToolsLogic.planStaleCacheRemovals(List.of("1-2"), null, null)
            .equals(List.of("1-2")), "no cache to keep");
        check(CompanionToolsLogic.planStaleCacheRemovals(null, "1-2", null).isEmpty(), "null input");
        check(CompanionToolsLogic.planStaleCacheRemovals(List.of(), null, null).isEmpty(), "empty input");
    }

    private static void testBinds() {
        check("/data/my tools".equals(CompanionToolsLogic.normalizeSafeHostDir("  /data/my tools///  ")),
            "trim whitespace and trailing slashes");
        for (String invalid : new String[]{null, "", " ", "/", "///", "relative", "/a:b", "/a\nb", "/a\rb", "/a\0b"}) {
            check(CompanionToolsLogic.normalizeSafeHostDir(invalid) == null, "unsafe host " + invalid);
            check(CompanionToolsLogic.buildBindSpec(invalid, "/guest", true) == null, "unsafe bind source");
            check(CompanionToolsLogic.buildBindSpec("/host", invalid, false) == null, "unsafe bind destination");
        }
        check("/host:/guest:ro".equals(CompanionToolsLogic.buildBindSpec(" /host// ", "/guest", true)),
            "read-only bind");
        check("/host:/guest".equals(CompanionToolsLogic.buildBindSpec("/host", "/guest", false)),
            "writable bind");
    }

    public static void main(String[] args) {
        testElfHeaders();
        testElfSegments();
        testCache();
        testBinds();
        System.out.println("CompanionToolsLogicTest: " + passed + " checks passed");
    }
}
