package today.honkai.oronix.usb;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

public final class UsbToolsLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putI32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putI64(byte[] b, int off, long v) {
        putI32(b, off, (int) v);
        putI32(b, off + 4, (int) (v >>> 32));
    }

    private static void writePhdr(byte[] elf, int off, int pType, int pFlags,
                                  long pOffset, long pVaddr, long pFilesz, long pMemsz, long pAlign) {
        putI32(elf, off, pType);
        putI32(elf, off + 4, pFlags);
        putI64(elf, off + 8, pOffset);
        putI64(elf, off + 16, pVaddr);
        putI64(elf, off + 24, pVaddr);
        putI64(elf, off + 32, pFilesz);
        putI64(elf, off + 40, pMemsz);
        putI64(elf, off + 48, pAlign);
    }

    /** Synthesizes a minimal valid static-pie (ET_DYN) or static (ET_EXEC) ARM64 ELF64 binary. */
    private static byte[] makeStaticArm64Elf(int eType, boolean withDynamic, boolean withDtNeeded,
                                             boolean withPtInterp) {
        int phnum = 1 + (withDynamic ? 1 : 0) + (withPtInterp ? 1 : 0);
        int phoff = 64;
        int dynOff = phoff + phnum * 56;
        int dynSize = withDynamic ? 48 : 0; /* up to 3 Elf64_Dyn entries */
        int totalSize = dynOff + dynSize + 64;
        byte[] elf = new byte[totalSize];

        /* e_ident */
        elf[0] = 0x7f;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = (byte) UsbToolsLogic.ELFCLASS64;
        elf[5] = (byte) UsbToolsLogic.ELFDATA2LSB;
        elf[6] = 1; /* EV_CURRENT */

        putU16(elf, 16, eType);
        putU16(elf, 18, UsbToolsLogic.EM_AARCH64);
        putI32(elf, 20, 1); /* EV_CURRENT */
        putI64(elf, 32, phoff);
        putU16(elf, 52, 64); /* e_ehsize */
        putU16(elf, 54, 56); /* e_phentsize */
        putU16(elf, 56, phnum);

        int idx = 0;
        writePhdr(elf, phoff + (idx++) * 56, UsbToolsLogic.PT_LOAD, 5, 0L, 0L, totalSize, totalSize + 4096L, 65536L);
        if (withPtInterp) {
            writePhdr(elf, phoff + (idx++) * 56, UsbToolsLogic.PT_INTERP, 4, dynOff, dynOff, 16L, 16L, 1L);
        }
        if (withDynamic) {
            writePhdr(elf, phoff + (idx++) * 56, UsbToolsLogic.PT_DYNAMIC, 6, dynOff, dynOff, dynSize, dynSize, 8L);
            /* First entry: DT_RELA (7) or DT_NEEDED (1) */
            putI64(elf, dynOff, withDtNeeded ? UsbToolsLogic.DT_NEEDED : 7L);
            putI64(elf, dynOff + 8, 0x100L);
            /* Second entry: DT_NULL (0) */
            putI64(elf, dynOff + 16, UsbToolsLogic.DT_NULL);
            putI64(elf, dynOff + 24, 0L);
        }
        return elf;
    }

    public static void main(String[] args) {
        /* 1. Frozen contract constants */
        check("assets/bin/arm64-v8a/oronix-usb-tools".equals(UsbToolsLogic.ASSET_REL_PATH),
            "ASSET_REL_PATH matches contract");
        check("/run/oronix/usb-tools".equals(UsbToolsLogic.GUEST_TOOLS_DIR),
            "GUEST_TOOLS_DIR matches contract");
        check("/run/oronix/vtty".equals(UsbToolsLogic.GUEST_VTTY_DIR),
            "GUEST_VTTY_DIR matches contract");
        check("oronix-usb-tools".equals(UsbToolsLogic.TOOL_BIN_NAME),
            "TOOL_BIN_NAME matches contract");
        check(Arrays.equals(
                new String[]{ "oronix-usb", "oronix-usb-serial", "oronix-usb-flash" },
                UsbToolsLogic.APPLET_LINKS),
            "APPLET_LINKS matches contract");
        check(UsbToolsLogic.MAX_ASSET_BYTES == 4 * 1024 * 1024,
            "MAX_ASSET_BYTES is 4 MiB");

        /* 2. Valid static ARM64 ELFs (static-pie ET_DYN with PT_DYNAMIC/0 DT_NEEDED, and ET_EXEC) */
        byte[] staticPie = makeStaticArm64Elf(UsbToolsLogic.ET_DYN, true, false, false);
        check(UsbToolsLogic.validateStaticArm64Elf(staticPie),
            "accepts static-pie ET_DYN ARM64 ELF with PT_DYNAMIC and 0 DT_NEEDED: "
                + UsbToolsLogic.validateStaticArm64ElfReason(staticPie));

        byte[] staticExec = makeStaticArm64Elf(UsbToolsLogic.ET_EXEC, false, false, false);
        check(UsbToolsLogic.validateStaticArm64Elf(staticExec),
            "accepts static ET_EXEC ARM64 ELF");

        /* 3. Rejection cases for validateStaticArm64Elf */
        check(!UsbToolsLogic.validateStaticArm64Elf(null), "rejects null");
        check(!UsbToolsLogic.validateStaticArm64Elf(new byte[0]), "rejects empty");
        check(!UsbToolsLogic.validateStaticArm64Elf(new byte[63]), "rejects < 64 bytes");

        byte[] badMagic = staticPie.clone();
        badMagic[0] = 0x7e;
        check(!UsbToolsLogic.validateStaticArm64Elf(badMagic), "rejects bad ELF magic");

        byte[] elf32 = staticPie.clone();
        elf32[4] = 1; /* ELFCLASS32 */
        check(!UsbToolsLogic.validateStaticArm64Elf(elf32), "rejects ELFCLASS32");

        byte[] bigEndian = staticPie.clone();
        bigEndian[5] = 2; /* ELFDATA2MSB */
        check(!UsbToolsLogic.validateStaticArm64Elf(bigEndian), "rejects big-endian ELF");

        byte[] relocObj = makeStaticArm64Elf(1 /* ET_REL */, false, false, false);
        check(!UsbToolsLogic.validateStaticArm64Elf(relocObj), "rejects ET_REL");

        byte[] x86Elf = staticPie.clone();
        putU16(x86Elf, 18, 62 /* EM_X86_64 */);
        check(!UsbToolsLogic.validateStaticArm64Elf(x86Elf), "rejects EM_X86_64");

        byte[] withInterp = makeStaticArm64Elf(UsbToolsLogic.ET_DYN, true, false, true);
        check(!UsbToolsLogic.validateStaticArm64Elf(withInterp), "rejects PT_INTERP");

        byte[] withNeeded = makeStaticArm64Elf(UsbToolsLogic.ET_DYN, true, true, false);
        check(!UsbToolsLogic.validateStaticArm64Elf(withNeeded), "rejects DT_NEEDED");

        /* Out-of-bounds program header table */
        byte[] badPhOff = staticExec.clone();
        putI64(badPhOff, 32, badPhOff.length - 10L);
        check(!UsbToolsLogic.validateStaticArm64Elf(badPhOff), "rejects phdr table past EOF");

        byte[] overlapEhdr = staticExec.clone();
        putI64(overlapEhdr, 32, 32L);
        check(!UsbToolsLogic.validateStaticArm64Elf(overlapEhdr), "rejects phdr overlapping ELF header");

        byte[] zeroPhnum = staticExec.clone();
        putU16(zeroPhnum, 56, 0);
        check(!UsbToolsLogic.validateStaticArm64Elf(zeroPhnum), "rejects e_phnum == 0");

        byte[] pnXnum = staticExec.clone();
        putU16(pnXnum, 56, 0xFFFF);
        check(!UsbToolsLogic.validateStaticArm64Elf(pnXnum), "rejects PN_XNUM (0xFFFF)");

        byte[] smallPhent = staticExec.clone();
        putU16(smallPhent, 54, 40);
        check(!UsbToolsLogic.validateStaticArm64Elf(smallPhent), "rejects e_phentsize < 56");

        byte[] badLoadBounds = staticExec.clone();
        putI64(badLoadBounds, 64 + 32, badLoadBounds.length + 1L); /* p_filesz past EOF */
        check(!UsbToolsLogic.validateStaticArm64Elf(badLoadBounds), "rejects PT_LOAD past EOF");

        byte[] badMemsz = staticExec.clone();
        putI64(badMemsz, 64 + 40, 10L); /* p_memsz < p_filesz */
        check(!UsbToolsLogic.validateStaticArm64Elf(badMemsz), "rejects PT_LOAD with p_memsz < p_filesz");

        byte[] noLoad = staticExec.clone();
        putI32(noLoad, 64, 4 /* PT_NOTE */);
        check(!UsbToolsLogic.validateStaticArm64Elf(noLoad), "rejects ELF with zero PT_LOAD");

        byte[] oversized = new byte[UsbToolsLogic.MAX_ASSET_BYTES + 1];
        System.arraycopy(staticExec, 0, oversized, 0, staticExec.length);
        check(!UsbToolsLogic.validateStaticArm64Elf(oversized), "rejects > MAX_ASSET_BYTES");

        /* Exact MAX_ASSET_BYTES valid binary accepted */
        byte[] exactMax = new byte[UsbToolsLogic.MAX_ASSET_BYTES];
        System.arraycopy(staticExec, 0, exactMax, 0, staticExec.length);
        check(UsbToolsLogic.validateStaticArm64Elf(exactMax), "accepts == MAX_ASSET_BYTES");

        /* 4. Cache directory naming & stale cache pruning planner */
        check("10002-1712345678901".equals(UsbToolsLogic.cacheDirName(10002L, 1712345678901L)),
            "cacheDirName formats <verCode>-<lastUpdateTime>");
        check("0-0".equals(UsbToolsLogic.cacheDirName(0L, 0L)), "cacheDirName allows 0-0");
        boolean threwNeg = false;
        try {
            UsbToolsLogic.cacheDirName(-1L, 100L);
        } catch (IllegalArgumentException expected) {
            threwNeg = true;
        }
        check(threwNeg, "cacheDirName rejects negative versionCode");

        List<String> existing = Arrays.asList(
            "100-1000", "101-2000", "102-3000", ".staging-1", "..", ".", "bad/name", "100-1000", null, ""
        );
        List<String> toRemove = UsbToolsLogic.planStaleCacheRemovals(existing, "102-3000", Collections.emptySet());
        check(Arrays.asList(".staging-1", "100-1000", "101-2000").equals(toRemove),
            "planStaleCacheRemovals prunes stale + staging, ignores unsafe/dup/keep: " + toRemove);

        List<String> withActive = UsbToolsLogic.planStaleCacheRemovals(
            existing, "102-3000", new HashSet<>(Collections.singletonList("101-2000")));
        check(Arrays.asList(".staging-1", "100-1000").equals(withActive),
            "planStaleCacheRemovals preserves active running cache dir: " + withActive);

        check(UsbToolsLogic.planStaleCacheRemovals(null, "102-3000", null).isEmpty(),
            "planStaleCacheRemovals handles null list and null activeNames");

        /* 5. Effective USB & vtty enablement helpers */
        check(!UsbToolsLogic.isUsbEffectivelyEnabled(false, false), "effectiveUsb(false, false) == false");
        check(!UsbToolsLogic.isUsbEffectivelyEnabled(false, true), "effectiveUsb(false, true) == false");
        check(!UsbToolsLogic.isUsbEffectivelyEnabled(true, false), "effectiveUsb(true, false) == false");
        check(UsbToolsLogic.isUsbEffectivelyEnabled(true, true), "effectiveUsb(true, true) == true");

        check(UsbToolsLogic.shouldStartVtty(true, true, true), "shouldStartVtty all true");
        check(!UsbToolsLogic.shouldStartVtty(false, true, true), "shouldStartVtty false when usb off");
        check(!UsbToolsLogic.shouldStartVtty(true, false, true), "shouldStartVtty false when tools missing");
        check(!UsbToolsLogic.shouldStartVtty(true, true, false), "shouldStartVtty false when rt missing");

        /* 5b. Per-instance USB toggle restart-needed truth table */
        check(!UsbToolsLogic.needsRestartAfterToggle(false, false, false), "stopped -> no restart (F,F,F)");
        check(!UsbToolsLogic.needsRestartAfterToggle(false, false, true), "stopped -> no restart (F,F,T)");
        check(!UsbToolsLogic.needsRestartAfterToggle(false, true, false), "stopped -> no restart (F,T,F)");
        check(!UsbToolsLogic.needsRestartAfterToggle(false, true, true), "stopped -> no restart (F,T,T)");
        check(!UsbToolsLogic.needsRestartAfterToggle(true, false, false), "running without USB, want OFF -> no restart");
        check(UsbToolsLogic.needsRestartAfterToggle(true, false, true), "running without USB, want ON -> restart");
        check(UsbToolsLogic.needsRestartAfterToggle(true, true, false), "running with USB, want OFF -> restart");
        check(!UsbToolsLogic.needsRestartAfterToggle(true, true, true), "running with USB, want ON -> no restart");

        /* 6. Bind specs & daemon command */
        check("/data/nb/usb-tools/1-2:/run/oronix/usb-tools:ro".equals(
                UsbToolsLogic.buildUsbToolsBindSpec("/data/nb/usb-tools/1-2/")),
            "buildUsbToolsBindSpec trims trailing slash and appends :ro");
        check("/data/nb/vtty/nix:/run/oronix/vtty".equals(
                UsbToolsLogic.buildVttyBindSpec("/data/nb/vtty/nix")),
            "buildVttyBindSpec builds guest /run/oronix/vtty bind");
        check(UsbToolsLogic.buildUsbToolsBindSpec("relative") == null, "rejects relative host dir");
        check(UsbToolsLogic.buildUsbToolsBindSpec("/") == null, "rejects root host dir");
        check(UsbToolsLogic.buildUsbToolsBindSpec("/bad:dir") == null, "rejects colon in host dir");
        check(UsbToolsLogic.buildVttyBindSpec(null) == null, "rejects null host dir");

        String cmd = UsbToolsLogic.buildVttyDaemonCommand();
        check(cmd.contains("'/run/oronix/usb-tools/oronix-usb-serial'")
                && cmd.contains("--vtty-daemon")
                && cmd.contains("'/run/oronix/vtty'"),
            "vtty daemon command targets frozen guest paths: " + cmd);

        System.out.println("UsbToolsLogicTest: " + passed + " checks passed");
    }
}
