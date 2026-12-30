package today.honkai.oronix.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class GuestScriptAssetsTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkThrows(Class<? extends Throwable> expected, Runnable action, String msg) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                passed++;
                return;
            }
            throw new AssertionError("FAIL: " + msg + " (threw " + t.getClass().getName() + ")", t);
        }
        throw new AssertionError("FAIL: " + msg + " (did not throw " + expected.getName() + ")");
    }

    private static final class ProcResult {
        final int exitCode;
        final String stdout;
        final String stderr;

        ProcResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private static ProcResult runProc(List<String> cmd, String pathEnv) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (pathEnv != null) {
            pb.environment().put("PATH", pathEnv);
        }
        Process p = pb.start();
        byte[] outBytes = p.getInputStream().readAllBytes();
        byte[] errBytes = p.getErrorStream().readAllBytes();
        int rc = p.waitFor();
        return new ProcResult(
            rc,
            new String(outBytes, StandardCharsets.UTF_8),
            new String(errBytes, StandardCharsets.UTF_8));
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRec(c);
        }
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        /* 1. Script name and relative path validation */
        check(GuestScriptAssets.isValidScriptName("patchelf-driver.sh"), "valid patchelf-driver.sh");
        check(GuestScriptAssets.isValidScriptName("a.sh"), "valid 1-char stem");
        check(GuestScriptAssets.isValidScriptName("0test_1.2-foo.sh"), "valid digits/underscore/dot/dash");
        String maxStem = "a" + "0".repeat(63) + ".sh";
        String overStem = "a" + "0".repeat(64) + ".sh";
        check(GuestScriptAssets.isValidScriptName(maxStem), "valid max 64-char stem");
        check(!GuestScriptAssets.isValidScriptName(overStem), "rejects 65-char stem");

        String[] badNames = {
            null, "", ".sh", ".hidden.sh", "-dash.sh", "_under.sh",
            "a..b.sh", "a..sh", "..sh", "../a.sh", "/a.sh", "/etc/a.sh",
            "bin/a.sh", "sub/a.sh", "Foo.sh", "PAT.sh", "foo bar.sh",
            "foo.bash", "foo.txt", "foo.sh.bak", "foo.sh\0", "foo\0.sh", "foo.sh\n"
        };
        for (String bad : badNames) {
            check(!GuestScriptAssets.isValidScriptName(bad), "rejects bad script name: " + bad);
        }

        check(GuestScriptAssets.isValidRelPath("bin/patchelf-driver.sh"), "valid bin relPath");
        check(GuestScriptAssets.isValidRelPath("tpl/sample-1.sh"), "valid tpl relPath");
        String[] badRelPaths = {
            null, "", "patchelf-driver.sh", "bin/", "tpl/", "/bin/a.sh", "/tpl/a.sh",
            "bin/sub/a.sh", "tpl/sub/a.sh", "bin/../bin/a.sh", "bin/a..b.sh",
            "other/a.sh", "bin/Foo.sh", "bin/a b.sh", "bin/a.txt", "bin/a.sh\0"
        };
        for (String bad : badRelPaths) {
            check(!GuestScriptAssets.isValidRelPath(bad), "rejects bad relPath: " + bad);
        }

        /* 2. Host auto-discovery, listing, caching, and missing/invalid load errors */
        List<String> binScripts = GuestScriptAssets.listBinScripts();
        check(binScripts.contains("patchelf-driver.sh"), "listBinScripts contains patchelf-driver.sh");
        checkThrows(UnsupportedOperationException.class, () -> binScripts.add("x.sh"),
            "listBinScripts returns unmodifiable list");
        List<String> tplScripts = GuestScriptAssets.listTplScripts();
        check(tplScripts != null, "listTplScripts returns non-null list");
        checkThrows(UnsupportedOperationException.class, () -> tplScripts.add("x.sh"),
            "listTplScripts returns unmodifiable list");

        String patchelfScript = GuestScriptAssets.load("bin/patchelf-driver.sh");
        check(patchelfScript != null && patchelfScript.startsWith("#!/bin/sh\n"),
            "load bin/patchelf-driver.sh succeeds");
        check(patchelfScript.equals(GuestScriptAssets.load("bin/patchelf-driver.sh")),
            "repeated load returns identical content");
        checkThrows(IllegalArgumentException.class, () -> GuestScriptAssets.load("../evil.sh"),
            "load rejects invalid relPath");
        checkThrows(IllegalStateException.class, () -> GuestScriptAssets.load("bin/does-not-exist.sh"),
            "load throws IllegalStateException for missing script");

        /* 3. Validate every packaged .sh asset under app/assets/scripts/{bin,tpl}/ */
        File scriptsRoot = new File("app/assets/scripts");
        check(scriptsRoot.isDirectory(), "app/assets/scripts directory exists");
        int validatedAssets = 0;
        for (String subdir : new String[]{ GuestScriptAssets.SUBDIR_BIN, GuestScriptAssets.SUBDIR_TPL }) {
            File dir = new File(scriptsRoot, subdir);
            if (!dir.isDirectory()) continue;
            List<String> listed = GuestScriptAssets.SUBDIR_BIN.equals(subdir)
                ? GuestScriptAssets.listBinScripts()
                : GuestScriptAssets.listTplScripts();
            File[] files = dir.listFiles();
            check(files != null, "listFiles non-null for " + dir);
            Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".sh")) continue;
                String name = f.getName();
                String relPath = subdir + "/" + name;
                check(GuestScriptAssets.isValidScriptName(name), "asset filename valid: " + relPath);
                check(listed.contains(name), "asset listed by GuestScriptAssets: " + relPath);
                String loaded = GuestScriptAssets.load(relPath);
                String onDisk = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                check(loaded.equals(onDisk), "loaded matches on-disk bytes: " + relPath);
                check(!loaded.isEmpty(), "asset non-empty: " + relPath);
                check(loaded.indexOf('\r') < 0, "asset is LF-only (no CR): " + relPath);
                check(loaded.endsWith("\n"), "asset ends with newline: " + relPath);
                ProcResult syn = runProc(Arrays.asList("/bin/sh", "-n", f.getAbsolutePath()), null);
                check(syn.exitCode == 0, "/bin/sh -n passed for " + relPath + ": " + syn.stderr);
                validatedAssets++;
            }
        }
        check(validatedAssets >= 1, "validated at least 1 packaged script asset");

        /* 4. guestBinPath and buildExecCmd quoting + validation */
        check("/etc/oronix/scripts/patchelf-driver.sh".equals(
            GuestScriptAssets.guestBinPath("patchelf-driver.sh")), "guestBinPath valid");
        checkThrows(IllegalArgumentException.class, () -> GuestScriptAssets.guestBinPath("../evil.sh"),
            "guestBinPath rejects invalid name");

        check("exec /bin/sh '/etc/oronix/scripts/patchelf-driver.sh'\n".equals(
            GuestScriptAssets.buildExecCmd("patchelf-driver.sh", Collections.emptyList())),
            "buildExecCmd with empty args");
        check("exec /bin/sh '/etc/oronix/scripts/patchelf-driver.sh'\n".equals(
            GuestScriptAssets.buildExecCmd("patchelf-driver.sh", null)),
            "buildExecCmd with null args");
        check("exec /bin/sh '/etc/oronix/scripts/patchelf-driver.sh' '/tmp/my dir/driver.so' 'a'\\''b'\n".equals(
            GuestScriptAssets.buildExecCmd("patchelf-driver.sh", Arrays.asList("/tmp/my dir/driver.so", "a'b"))),
            "buildExecCmd quotes spaces and single quotes");
        checkThrows(IllegalArgumentException.class,
            () -> GuestScriptAssets.buildExecCmd("Bad.sh", Collections.emptyList()),
            "buildExecCmd rejects invalid script name");
        checkThrows(IllegalArgumentException.class,
            () -> GuestScriptAssets.buildExecCmd("patchelf-driver.sh", Collections.singletonList(null)),
            "buildExecCmd rejects null arg");
        checkThrows(IllegalArgumentException.class,
            () -> GuestScriptAssets.buildExecCmd("patchelf-driver.sh", Collections.singletonList("bad\0arg")),
            "buildExecCmd rejects NUL arg");

        /* 5. initFromDirectory isolation, sorting, missing subdir, and cache clearing */
        File tmpDir = Files.createTempDirectory("oronix-script-assets-test-").toFile();
        try {
            File tmpBin = new File(tmpDir, "bin");
            check(tmpBin.mkdirs(), "mkdir temp bin");
            Files.write(new File(tmpBin, "z-last.sh").toPath(),
                "#!/bin/sh\necho z\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(tmpBin, "a-first.sh").toPath(),
                "#!/bin/sh\necho a\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(tmpBin, "notes.txt").toPath(),
                "ignore me\n".getBytes(StandardCharsets.UTF_8));
            check(new File(tmpBin, "nested.sh").mkdirs(), "mkdir nested.sh dir");

            GuestScriptAssets.initFromDirectory(tmpDir);
            check(Arrays.asList("a-first.sh", "z-last.sh").equals(GuestScriptAssets.listBinScripts()),
                "initFromDirectory lists sorted regular *.sh files only");
            check(GuestScriptAssets.listTplScripts().isEmpty(),
                "missing tpl subdir yields empty list");
            check("#!/bin/sh\necho a\n".equals(GuestScriptAssets.load("bin/a-first.sh")),
                "loads script from temp root");
            checkThrows(IllegalStateException.class, () -> GuestScriptAssets.load("bin/patchelf-driver.sh"),
                "initFromDirectory clears prior cache");

            /* Restore real app/assets/scripts directory */
            GuestScriptAssets.initFromDirectory(scriptsRoot);
            check(GuestScriptAssets.listBinScripts().contains("patchelf-driver.sh"),
                "restored real scripts root");

            /* 6. End-to-end execution of app/assets/scripts/bin/patchelf-driver.sh */
            File realScript = new File(scriptsRoot, "bin/patchelf-driver.sh");

            /* Bad arg counts exit 2 against the real script directly */
            for (List<String> badCall : Arrays.asList(
                    Arrays.asList("/bin/sh", realScript.getAbsolutePath()),
                    Arrays.asList("/bin/sh", realScript.getAbsolutePath(), "/tmp/a.so"),
                    Arrays.asList("/bin/sh", realScript.getAbsolutePath(), "/tmp/a.so", "/rpath", "only-old"),
                    Arrays.asList("/bin/sh", realScript.getAbsolutePath(), "1", "2", "3", "4", "5"))) {
                ProcResult badRes = runProc(badCall, null);
                check(badRes.exitCode == 2, "patchelf-driver.sh exits 2 on bad argc=" + (badCall.size() - 2));
            }

            /* If the host OS happens to have a system /usr/bin/patchelf (e.g. Ubuntu CI),
             * shadow only the fixed guest candidate paths in a temp copy so PATH lookup and
             * missing-patchelf tests remain deterministic on any host machine. */
            String[] fixedCandidates = {
                "/root/.local/state/oronix/runtime/bin/patchelf",
                "/root/.nix-profile/bin/patchelf",
                "/nix/var/nix/profiles/default/bin/patchelf",
                "/usr/bin/patchelf"
            };
            boolean hasHostCandidate = false;
            for (String cand : fixedCandidates) {
                if (new File(cand).canExecute()) {
                    hasHostCandidate = true;
                    break;
                }
            }
            File execScript = realScript;
            if (hasHostCandidate) {
                String rewritten = patchelfScript;
                String absentPrefix = new File(tmpDir, "absent").getAbsolutePath();
                for (String cand : fixedCandidates) {
                    rewritten = rewritten.replace(cand, absentPrefix + cand);
                }
                execScript = new File(tmpDir, "patchelf-driver-sandbox.sh");
                Files.write(execScript.toPath(), rewritten.getBytes(StandardCharsets.UTF_8));
            }

            File stubPathDir = new File(tmpDir, "stub-bin");
            File emptyPathDir = new File(tmpDir, "empty-bin");
            check(stubPathDir.mkdirs() && emptyPathDir.mkdirs(), "mkdir stub/empty PATH dirs");
            File stubPatchelf = new File(stubPathDir, "patchelf");
            Files.write(stubPatchelf.toPath(),
                ("#!/bin/sh\nfor a in \"$@\"; do echo \"[$a]\"; done\n").getBytes(StandardCharsets.UTF_8));
            check(stubPatchelf.setExecutable(true), "stub patchelf executable");

            /* 2-arg mode */
            ProcResult res2 = runProc(
                Arrays.asList("/bin/sh", execScript.getAbsolutePath(),
                    "/tmp/my dir/driver.so", "/run/oronix/gpu/current/lib:/usr/lib"),
                stubPathDir.getAbsolutePath());
            String expect2 = "[--page-size]\n[65536]\n[--set-rpath]\n"
                + "[/run/oronix/gpu/current/lib:/usr/lib]\n[/tmp/my dir/driver.so]\n";
            check(res2.exitCode == 0 && expect2.equals(res2.stdout),
                "patchelf-driver.sh 2-arg mode: rc=" + res2.exitCode + " out=" + res2.stdout + " err=" + res2.stderr);

            /* 4-arg --replace-needed mode */
            ProcResult res4 = runProc(
                Arrays.asList("/bin/sh", execScript.getAbsolutePath(),
                    "/tmp/driver.so", "/run/oronix/gpu/current/lib",
                    "libSPIRV-Tools.so", "libSPIRV-Tools-shared.so"),
                stubPathDir.getAbsolutePath());
            String expect4 = "[--page-size]\n[65536]\n[--set-rpath]\n"
                + "[/run/oronix/gpu/current/lib]\n[--replace-needed]\n"
                + "[libSPIRV-Tools.so]\n[libSPIRV-Tools-shared.so]\n[/tmp/driver.so]\n";
            check(res4.exitCode == 0 && expect4.equals(res4.stdout),
                "patchelf-driver.sh 4-arg mode: rc=" + res4.exitCode + " out=" + res4.stdout + " err=" + res4.stderr);

            /* Missing patchelf -> exit 127 + stderr message */
            ProcResult resMissing = runProc(
                Arrays.asList("/bin/sh", execScript.getAbsolutePath(),
                    "/tmp/driver.so", "/run/oronix/gpu/current/lib"),
                emptyPathDir.getAbsolutePath());
            check(resMissing.exitCode == 127
                    && resMissing.stderr.contains("patchelf binary not found in guest instance"),
                "patchelf-driver.sh exits 127 when patchelf missing: rc=" + resMissing.exitCode
                    + " err=" + resMissing.stderr);
        } finally {
            deleteRec(tmpDir);
        }

        System.out.println("GuestScriptAssetsTest: " + passed + " checks passed");
    }
}
