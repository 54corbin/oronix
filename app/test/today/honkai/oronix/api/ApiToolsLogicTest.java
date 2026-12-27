package today.honkai.oronix.api;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM unit tests for {@link ApiToolsLogic}.
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class ApiToolsLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        /* 1. Effective enablement truth table */
        check(!ApiToolsLogic.isApiEffectivelyEnabled(false, false), "effective(F,F) == false");
        check(!ApiToolsLogic.isApiEffectivelyEnabled(false, true), "effective(F,T) == false");
        check(!ApiToolsLogic.isApiEffectivelyEnabled(true, false), "effective(T,F) == false");
        check(ApiToolsLogic.isApiEffectivelyEnabled(true, true), "effective(T,T) == true");

        /* 2. Restart-after-toggle truth table */
        check(!ApiToolsLogic.needsRestartAfterToggle(false, false, false), "stopped (F,F,F) -> no restart");
        check(!ApiToolsLogic.needsRestartAfterToggle(false, false, true), "stopped (F,F,T) -> no restart");
        check(!ApiToolsLogic.needsRestartAfterToggle(false, true, false), "stopped (F,T,F) -> no restart");
        check(!ApiToolsLogic.needsRestartAfterToggle(false, true, true), "stopped (F,T,T) -> no restart");
        check(!ApiToolsLogic.needsRestartAfterToggle(true, false, false), "running off, want off -> no restart");
        check(ApiToolsLogic.needsRestartAfterToggle(true, false, true), "running off, want on -> restart");
        check(ApiToolsLogic.needsRestartAfterToggle(true, true, false), "running on, want off -> restart");
        check(!ApiToolsLogic.needsRestartAfterToggle(true, true, true), "running on, want on -> no restart");

        /* 3. Cache directory naming */
        check("10001-1712345678901-t1".equals(ApiToolsLogic.cacheDirName(10001L, 1712345678901L, true)),
            "cacheDirName with termuxCompat=true");
        check("10001-1712345678901-t0".equals(ApiToolsLogic.cacheDirName(10001L, 1712345678901L, false)),
            "cacheDirName with termuxCompat=false");
        check("0-0-t0".equals(ApiToolsLogic.cacheDirName(0L, 0L, false)), "cacheDirName allows 0-0-t0");

        boolean threw = false;
        try {
            ApiToolsLogic.cacheDirName(-1L, 100L, true);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "cacheDirName rejects negative versionCode");

        threw = false;
        try {
            ApiToolsLogic.cacheDirName(1L, -5L, false);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "cacheDirName rejects negative lastUpdateTime");

        /* 4. Planned symlinks */
        List<String> coreOnly = ApiToolsLogic.plannedSymlinks(false);
        check(coreOnly.size() == 1 && "oronix-api".equals(coreOnly.get(0)),
            "plannedSymlinks(false) == [oronix-api]");

        List<String> withCompat = ApiToolsLogic.plannedSymlinks(true);
        check(withCompat.size() == 25, "plannedSymlinks(true) has 25 links (got " + withCompat.size() + ")");
        check("oronix-api".equals(withCompat.get(0)), "first link is oronix-api");
        check(withCompat.contains("termux-battery-status"), "contains termux-battery-status");
        check(withCompat.contains("termux-camera-photo"), "contains termux-camera-photo");
        check(withCompat.contains("termux-open-url"), "contains termux-open-url");
        Set<String> uniqueLinks = new HashSet<>(withCompat);
        check(uniqueLinks.size() == withCompat.size(), "all 25 symlink names are unique");

        threw = false;
        try {
            withCompat.add("extra");
        } catch (UnsupportedOperationException expected) {
            threw = true;
        }
        check(threw, "plannedSymlinks returns unmodifiable list");

        /* 5. Read-only bind spec formatting */
        check("/data/nb/api-tools/1-2-t1:/run/oronix/api-tools:ro".equals(
                ApiToolsLogic.buildApiToolsBindSpec("/data/nb/api-tools/1-2-t1/")),
            "buildApiToolsBindSpec trims trailing slash and appends :ro");
        check("/data/nb/api-tools/1-2-t0:/run/oronix/api-tools:ro".equals(
                ApiToolsLogic.buildApiToolsBindSpec("  /data/nb/api-tools/1-2-t0///  ")),
            "buildApiToolsBindSpec trims whitespace and repeated slashes");
        check(ApiToolsLogic.buildApiToolsBindSpec(null) == null, "rejects null hostDir");
        check(ApiToolsLogic.buildApiToolsBindSpec("") == null, "rejects empty hostDir");
        check(ApiToolsLogic.buildApiToolsBindSpec("/") == null, "rejects root hostDir");
        check(ApiToolsLogic.buildApiToolsBindSpec("relative/path") == null, "rejects relative hostDir");
        check(ApiToolsLogic.buildApiToolsBindSpec("/bad:colon") == null, "rejects colon in hostDir");
        check(ApiToolsLogic.buildApiToolsBindSpec("/bad\nnewline") == null, "rejects newline in hostDir");
        check(ApiToolsLogic.buildApiToolsBindSpec("/bad\0nul") == null, "rejects NUL in hostDir");

        /* 6. Stale cache pruning planner */
        List<String> existing = Arrays.asList(
            "100-1000-t0", "100-1000-t1", "101-2000-t1", ".staging-1", "..", ".", "bad/name",
            "100-1000-t0", null, ""
        );
        List<String> toRemove = ApiToolsLogic.planStaleCacheRemovals(
            existing, "101-2000-t1", Collections.emptySet());
        check(Arrays.asList(".staging-1", "100-1000-t0", "100-1000-t1").equals(toRemove),
            "prunes stale + staging, ignores unsafe/dup/keep: " + toRemove);

        List<String> withActive = ApiToolsLogic.planStaleCacheRemovals(
            existing, "101-2000-t1", new HashSet<>(Collections.singletonList("100-1000-t1")));
        check(Arrays.asList(".staging-1", "100-1000-t0").equals(withActive),
            "preserves active running cache dir: " + withActive);

        check(ApiToolsLogic.planStaleCacheRemovals(null, "101-2000-t1", null).isEmpty(),
            "handles null existingNames and null activeDirNames");

        System.out.println("ApiToolsLogicTest: " + passed + " checks passed");
    }
}
