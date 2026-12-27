package today.honkai.oronix.api;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import today.honkai.oronix.core.CompanionToolsLogic;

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

        /* 3. Extractor configuration and compatibility-specific cache names */
        CompanionToolsLogic.Spec spec = ApiToolsLogic.EXTRACTOR_SPEC;
        check(ApiBridgeLogic.COMPANION_PACKAGE.equals(spec.companionPackage), "API package");
        check("api-tools".equals(spec.cacheSubdir), "API cache");
        check(ApiBridgeLogic.ASSET_REL_PATH.equals(spec.assetRelPath), "API asset");
        check(ApiBridgeLogic.TOOL_BIN_NAME.equals(spec.toolBinName), "API binary");
        check(spec.maxAssetBytes == ApiBridgeLogic.MAX_ASSET_BYTES, "API size limit");
        check("ApiTools".equals(spec.logSource), "API log source");
        check("10001-1712345678901-t1".equals(ApiToolsLogic.cacheDirName(10001L, 1712345678901L, true)),
            "cacheDirName with termuxCompat=true");
        check("10001-1712345678901-t0".equals(ApiToolsLogic.cacheDirName(10001L, 1712345678901L, false)),
            "cacheDirName with termuxCompat=false");
        check("0-0-t0".equals(ApiToolsLogic.cacheDirName(0L, 0L, false)), "cacheDirName allows 0-0-t0");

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

        boolean threw = false;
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
        check(ApiToolsLogic.buildApiToolsBindSpec("/bad:colon") == null, "rejects colon in hostDir");

        System.out.println("ApiToolsLogicTest: " + passed + " checks passed");
    }
}
