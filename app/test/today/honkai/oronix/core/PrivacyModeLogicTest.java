package today.honkai.oronix.core;

/**
 * Pure-JVM unit tests for {@link PrivacyModeLogic}:
 * timeout normalization, cold-start lock, foreground/background refcounting, multi-window
 * transitions, config-change recreate immunity, background relock timeouts, single-use
 * external-intent grace & screen-off invalidation, anti-deadlock fallback, auxiliary
 * privacy policies, and API 29..35+ authentication strategy selection.
 */
public final class PrivacyModeLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testTimeoutNormalization();
        testColdStartAndAntiDeadlock();
        testInternalWindowSwitchingNeverLocks();
        testBackgroundRelockTimeouts();
        testConfigChangeRecreateDoesNotRelock();
        testExternalIntentGraceAndScreenOffInvalidation();
        testScreenOffAndManualLockAndPolicyChanges();
        testLazyBackgroundTimeoutEvaluation();
        testAuxiliaryPolicies();
        testSelectAuthStrategy();
        testTimeoutStrictnessAndSummaryClassification();

        System.out.println("PrivacyModeLogicTest: ALL " + passed + " CHECKS PASSED");
    }

    private static void testTimeoutNormalization() {
        check(PrivacyModeLogic.TIMEOUT_IMMEDIATE == 0L, "TIMEOUT_IMMEDIATE == 0");
        check(PrivacyModeLogic.TIMEOUT_1M == 60_000L, "TIMEOUT_1M == 60000");
        check(PrivacyModeLogic.TIMEOUT_5M == 300_000L, "TIMEOUT_5M == 300000");
        check(PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY == -1L, "TIMEOUT_SCREEN_OFF_ONLY == -1");
        check(PrivacyModeLogic.DEFAULT_RELOCK_TIMEOUT_MS == PrivacyModeLogic.TIMEOUT_1M, "default timeout is 1m");
        check(PrivacyModeLogic.MAX_EXTERNAL_INTENT_GRACE_MS == 120_000L, "max external intent grace is 120s");

        check(PrivacyModeLogic.normalizeTimeoutMs(PrivacyModeLogic.TIMEOUT_IMMEDIATE) == 0L, "keep 0");
        check(PrivacyModeLogic.normalizeTimeoutMs(PrivacyModeLogic.TIMEOUT_1M) == 60_000L, "keep 1m");
        check(PrivacyModeLogic.normalizeTimeoutMs(PrivacyModeLogic.TIMEOUT_5M) == 300_000L, "keep 5m");
        check(PrivacyModeLogic.normalizeTimeoutMs(PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY) == -1L, "keep screen-off-only");

        long[] invalid = { -2L, -100L, 1L, 30_000L, 120_000L, 600_000L, Long.MIN_VALUE, Long.MAX_VALUE };
        for (long raw : invalid) {
            check(PrivacyModeLogic.normalizeTimeoutMs(raw) == PrivacyModeLogic.TIMEOUT_1M,
                "invalid timeout " + raw + " normalizes to 1m");
        }
    }

    private static void testColdStartAndAntiDeadlock() {
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();

        /* Disabled app lock -> starts unlocked */
        s.initColdStart(false, true);
        check(!s.locked && s.startedActivities == 0
            && s.backgroundedAtMs == PrivacyModeLogic.NO_TIMESTAMP
            && s.externalIntentGraceUntilMs == PrivacyModeLogic.NO_TIMESTAMP,
            "cold start with appLock=false is unlocked");

        /* Enabled app lock + device secure -> starts locked */
        boolean changed = s.initColdStart(true, true);
        check(changed && s.locked && s.startedActivities == 0,
            "cold start with appLock=true & deviceSecure=true starts locked");

        /* Anti-deadlock: enabled app lock but device has no lock screen -> starts unlocked */
        changed = s.initColdStart(true, false);
        check(changed && !s.locked,
            "cold start with deviceSecure=false degrades safely to unlocked");

        /* Anti-deadlock during runtime: locked app auto-unlocks if device security disappears */
        s.initColdStart(true, true);
        check(s.locked, "locked initially");
        changed = s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_1M, false);
        check(changed && !s.locked && s.startedActivities == 1,
            "removing device lock screen releases lock on activity start");

        /* FLAG_SECURE remains preserved even when deviceSecure is false */
        check(PrivacyModeLogic.shouldApplyScreenSecure(true, false),
            "FLAG_SECURE stays enabled regardless of deviceSecure");
        check(PrivacyModeLogic.shouldApplyScreenSecure(false, true),
            "FLAG_SECURE always enabled on PrivacyLockActivity");
        check(!PrivacyModeLogic.shouldApplyScreenSecure(false, false),
            "FLAG_SECURE off when disabled and not lock screen");
    }

    private static void testInternalWindowSwitchingNeverLocks() {
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);

        /* Cold start MainActivity -> still locked until verified */
        s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        check(s.locked && s.startedActivities == 1, "MainActivity starts while locked");

        /* PrivacyLockActivity starts on top, MainActivity stops -> startedActivities stays > 0 */
        s.onActivityStarted(1_050L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        check(s.startedActivities == 2 && s.locked, "lock screen stacks on MainActivity");
        s.onActivityStopped(1_100L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false);
        check(s.startedActivities == 1 && s.locked, "MainActivity stops behind lock screen");

        /* User unlocks -> PrivacyLockActivity hands back to MainActivity -> NEVER re-locks even with IMMEDIATE */
        check(s.onUnlocked() && !s.locked, "unlock succeeds");
        s.onActivityStarted(1_500L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        s.onActivityStopped(1_550L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false);
        check(!s.locked && s.startedActivities == 1 && s.backgroundedAtMs == PrivacyModeLogic.NO_TIMESTAMP,
            "returning from lock screen to MainActivity does not relock");

        /* Switching from MainActivity to WaylandActivity / multi-window (1 -> 2 -> 1 -> 2 -> 1) */
        for (int i = 0; i < 5; i++) {
            long t = 10_000L + i * 120_000L;
            check(!s.onActivityStarted(t, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true),
                "opening sibling window never locks #" + i);
            check(s.startedActivities == 2 && !s.locked, "two active windows #" + i);
            check(!s.onActivityStopped(t + 50L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false),
                "stopping previous window keeps startedActivities > 0 #" + i);
            check(s.startedActivities == 1 && !s.locked && s.backgroundedAtMs == PrivacyModeLogic.NO_TIMESTAMP,
                "no background timestamp while internal activity stays visible #" + i);
        }
    }

    private static void testBackgroundRelockTimeouts() {
        /* 1. TIMEOUT_IMMEDIATE (0ms): locks as soon as last activity stops */
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);
        s.onActivityStarted(0L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        s.onUnlocked();

        boolean changed = s.onActivityStopped(0L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false);
        check(changed && s.locked && s.startedActivities == 0 && s.backgroundedAtMs == 0L,
            "TIMEOUT_IMMEDIATE locks immediately on last activity stop (even at nowMs=0)");
        s.onActivityStarted(1L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        check(s.locked, "remains locked when resuming after immediate lock");

        /* 2. TIMEOUT_1M (60,000ms): boundary at 59,999ms vs 60,000ms */
        s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);
        s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_1M, true);
        s.onUnlocked();

        changed = s.onActivityStopped(10_000L, true, PrivacyModeLogic.TIMEOUT_1M, true, false);
        check(!changed && !s.locked && s.backgroundedAtMs == 10_000L,
            "1m timeout does not lock immediately on stop");
        changed = s.onActivityStarted(69_999L, true, PrivacyModeLogic.TIMEOUT_1M, true);
        check(!changed && !s.locked && s.backgroundedAtMs == PrivacyModeLogic.NO_TIMESTAMP,
            "59,999ms in background stays unlocked");

        s.onActivityStopped(70_000L, true, PrivacyModeLogic.TIMEOUT_1M, true, false);
        changed = s.onActivityStarted(130_000L, true, PrivacyModeLogic.TIMEOUT_1M, true);
        check(changed && s.locked && s.backgroundedAtMs == PrivacyModeLogic.NO_TIMESTAMP,
            "exactly 60,000ms in background relocks");

        /* 3. TIMEOUT_5M (300,000ms): boundary at 299,999ms vs 300,000ms */
        s.onUnlocked();
        s.onActivityStopped(200_000L, true, PrivacyModeLogic.TIMEOUT_5M, true, false);
        check(!s.onActivityStarted(499_999L, true, PrivacyModeLogic.TIMEOUT_5M, true) && !s.locked,
            "299,999ms stays unlocked for 5m timeout");
        s.onActivityStopped(500_000L, true, PrivacyModeLogic.TIMEOUT_5M, true, false);
        check(s.onActivityStarted(800_000L, true, PrivacyModeLogic.TIMEOUT_5M, true) && s.locked,
            "300,000ms relocks for 5m timeout");

        /* 4. TIMEOUT_SCREEN_OFF_ONLY (-1): never locks purely from background duration */
        s.onUnlocked();
        s.onActivityStopped(1_000L, true, PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY, true, false);
        check(!s.onActivityStarted(99_999_999L, true, PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY, true) && !s.locked,
            "TIMEOUT_SCREEN_OFF_ONLY never relocks from background time alone");

        /* 5. Backwards clock anomaly handled safely */
        s.onActivityStopped(50_000L, true, PrivacyModeLogic.TIMEOUT_1M, true, false);
        check(!s.onActivityStarted(40_000L, true, PrivacyModeLogic.TIMEOUT_1M, true) && !s.locked,
            "clock jump backwards does not spuriously relock for positive timeout");
    }

    private static void testConfigChangeRecreateDoesNotRelock() {
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);
        s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        s.onUnlocked();

        /* Activity.recreate() calls onStop(changingConfigurations=true) then new Activity onStart */
        boolean changed = s.onActivityStopped(2_000L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, true);
        check(!changed && !s.locked && s.startedActivities == 0
            && s.backgroundedAtMs == PrivacyModeLogic.NO_TIMESTAMP,
            "changingConfigurations stop does not set backgroundedAtMs or relock");
        changed = s.onActivityStarted(2_050L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        check(!changed && !s.locked && s.startedActivities == 1,
            "recreated activity starts unlocked even under TIMEOUT_IMMEDIATE");
    }

    private static void testExternalIntentGraceAndScreenOffInvalidation() {
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);
        s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true);
        s.onUnlocked();

        /* 1. Grace shields SAF picker return even under TIMEOUT_IMMEDIATE, then clears immediately on return */
        s.beginExternalIntentGrace(10_000L);
        check(s.externalIntentGraceUntilMs == 130_000L, "default grace is 120s");
        check(!s.onActivityStopped(10_010L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false) && !s.locked,
            "grace suppresses immediate lock on SAF launch");
        check(!s.onActivityStarted(130_000L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true) && !s.locked,
            "returning at exact grace boundary stays unlocked");
        check(s.externalIntentGraceUntilMs == PrivacyModeLogic.NO_TIMESTAMP,
            "grace cleared immediately upon returning to foreground");

        /* Second stop without new grace locks immediately */
        check(s.onActivityStopped(130_100L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false) && s.locked,
            "subsequent stop without fresh grace locks immediately");

        /* 2. Returning AFTER grace expires -> relocks */
        s.onUnlocked();
        s.beginExternalIntentGrace(200_000L, 999_999L); /* clamped to 120,000ms */
        check(s.externalIntentGraceUntilMs == 320_000L, "oversized grace clamped to MAX_EXTERNAL_INTENT_GRACE_MS");
        s.onActivityStopped(200_050L, true, PrivacyModeLogic.TIMEOUT_1M, true, false);
        check(s.onActivityStarted(320_001L, true, PrivacyModeLogic.TIMEOUT_1M, true) && s.locked,
            "returning 1ms after grace expiration with elapsed >= timeout relocks");
        check(s.externalIntentGraceUntilMs == PrivacyModeLogic.NO_TIMESTAMP, "expired grace cleared on return");

        /* 3. ACTION_SCREEN_OFF immediately invalidates external-intent grace even when lockOnScreenOff=false */
        s.onUnlocked();
        s.beginExternalIntentGrace(400_000L);
        s.onActivityStopped(400_010L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true, false);
        check(!s.locked && s.isInExternalIntentGrace(400_020L), "grace active before screen off");
        s.onScreenOff(true, false, true);
        check(s.externalIntentGraceUntilMs == PrivacyModeLogic.NO_TIMESTAMP,
            "screen off invalidates external intent grace even if lockOnScreenOff=false");
        check(s.onActivityStarted(400_050L, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, true) && s.locked,
            "returning after screen off relocks because grace was invalidated");

        /* 4. ACTION_SCREEN_OFF with lockOnScreenOff=true locks immediately and clears grace */
        s.onUnlocked();
        s.beginExternalIntentGrace(500_000L);
        check(s.onScreenOff(true, true, true) && s.locked
            && s.externalIntentGraceUntilMs == PrivacyModeLogic.NO_TIMESTAMP,
            "screen off with lockOnScreenOff=true locks immediately and clears grace");

        /* 5. Explicit clearExternalIntentGrace */
        s.onUnlocked();
        s.beginExternalIntentGrace(600_000L);
        check(s.isInExternalIntentGrace(600_000L), "grace active");
        s.clearExternalIntentGrace();
        check(!s.isInExternalIntentGrace(600_000L), "clearExternalIntentGrace clears immediately");
    }

    private static void testScreenOffAndManualLockAndPolicyChanges() {
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);
        s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_1M, true);
        s.onUnlocked();

        /* Screen off when appLock=false does not lock */
        check(!s.onScreenOff(false, true, true) && !s.locked, "screen off ignored when appLock=false");
        /* Screen off when deviceSecure=false does not lock */
        check(!s.onScreenOff(true, true, false) && !s.locked, "screen off ignored when deviceSecure=false");
        /* Screen off when appLock=true & lockOnScreenOff=true & deviceSecure=true -> locks */
        check(s.onScreenOff(true, true, true) && s.locked, "screen off locks");
        /* Duplicate screen off returns changed=false */
        check(!s.onScreenOff(true, true, true) && s.locked, "duplicate screen off is idempotent");

        /* Turning off App Lock via policy change immediately unlocks */
        check(s.onPolicyChanged(false, true) && !s.locked, "disabling app lock unlocks");

        /* Re-enabling App Lock in foreground does not immediately lock the settings screen */
        check(!s.onPolicyChanged(true, true) && !s.locked, "enabling app lock in foreground stays unlocked");

        /* Manual lockNow locks when enabled & secure, no-op when disabled or insecure */
        check(!s.lockNow(false, true) && !s.locked, "lockNow ignored when disabled");
        check(!s.lockNow(true, false) && !s.locked, "lockNow ignored when deviceSecure=false");
        check(s.lockNow(true, true) && s.locked, "lockNow locks when enabled & secure");
        check(!s.lockNow(true, true) && s.locked, "duplicate lockNow is idempotent");

        /* Policy change when deviceSecure becomes false unlocks (anti-deadlock) */
        check(s.onPolicyChanged(true, false) && !s.locked, "deviceSecure=false policy refresh unlocks");
    }

    private static void testLazyBackgroundTimeoutEvaluation() {
        PrivacyModeLogic.State s = new PrivacyModeLogic.State();
        s.initColdStart(true, true);
        s.onActivityStarted(1_000L, true, PrivacyModeLogic.TIMEOUT_1M, true);
        s.onUnlocked();
        s.onActivityStopped(10_000L, true, PrivacyModeLogic.TIMEOUT_1M, true, false);

        /* Before timeout: DocumentsProvider / shortcut cold check sees unlocked */
        check(!s.evaluateLocked(69_999L, true, PrivacyModeLogic.TIMEOUT_1M, true) && !s.locked,
            "lazy evaluation before 1m stays unlocked");
        /* At timeout: lazily transitions to locked without waiting for Activity.onStart */
        check(s.evaluateLocked(70_000L, true, PrivacyModeLogic.TIMEOUT_1M, true) && s.locked,
            "lazy evaluation at 1m transitions to locked");
        /* If device security disappears while locked: lazily unlocks */
        check(s.evaluateLocked(71_000L, true, PrivacyModeLogic.TIMEOUT_1M, false) && !s.locked,
            "lazy evaluation unlocks when deviceSecure=false");
    }

    private static void testAuxiliaryPolicies() {
        /* shouldRedactNotifications */
        check(!PrivacyModeLogic.shouldRedactNotifications(false, false), "no redact when pref=false & unlocked");
        check(PrivacyModeLogic.shouldRedactNotifications(true, false), "redact when pref=true & unlocked");
        check(PrivacyModeLogic.shouldRedactNotifications(false, true), "redact when pref=false & locked");
        check(PrivacyModeLogic.shouldRedactNotifications(true, true), "redact when pref=true & locked");

        /* shouldGateExports */
        check(!PrivacyModeLogic.shouldGateExports(false, true, true), "exports ungated when appLock=false");
        check(!PrivacyModeLogic.shouldGateExports(true, false, true), "exports ungated when protectExports=false");
        check(!PrivacyModeLogic.shouldGateExports(true, true, false), "exports ungated when deviceSecure=false");
        check(PrivacyModeLogic.shouldGateExports(true, true, true), "exports gated when all 3 true");

        /* shouldBlockDocumentsProvider */
        check(PrivacyModeLogic.shouldBlockDocumentsProvider(true, true, true), "blocks provider when locked");
        check(!PrivacyModeLogic.shouldBlockDocumentsProvider(true, false, true), "allows provider when unlocked");
        check(!PrivacyModeLogic.shouldBlockDocumentsProvider(false, true, true), "allows provider when appLock=false");
        check(!PrivacyModeLogic.shouldBlockDocumentsProvider(true, true, false), "allows provider when deviceSecure=false");

        /* shouldStopCastOnLock */
        check(PrivacyModeLogic.shouldStopCastOnLock(true, true, true), "stops cast when locked");
        check(!PrivacyModeLogic.shouldStopCastOnLock(true, false, true), "keeps cast when unlocked");
        check(!PrivacyModeLogic.shouldStopCastOnLock(false, true, true), "keeps cast when appLock=false");
        check(!PrivacyModeLogic.shouldStopCastOnLock(true, true, false), "keeps cast when deviceSecure=false");

        /* shouldWarnOnCastStart */
        check(!PrivacyModeLogic.shouldWarnOnCastStart(false, false), "no cast warning when privacy off");
        check(PrivacyModeLogic.shouldWarnOnCastStart(true, false), "cast warning when appLock=true");
        check(PrivacyModeLogic.shouldWarnOnCastStart(false, true), "cast warning when screenSecure=true");
        check(PrivacyModeLogic.shouldWarnOnCastStart(true, true), "cast warning when both true");
    }

    private static void testSelectAuthStrategy() {
        /* API 30..35+ */
        check(PrivacyModeLogic.selectAuthStrategy(30, PrivacyModeLogic.BIO_SUCCESS, true)
            == PrivacyModeLogic.AuthStrategy.API30_BIOMETRIC_OR_CRED, "API 30 success -> API30_BIOMETRIC_OR_CRED");
        check(PrivacyModeLogic.selectAuthStrategy(35, PrivacyModeLogic.BIO_SUCCESS, true)
            == PrivacyModeLogic.AuthStrategy.API30_BIOMETRIC_OR_CRED, "API 35 success -> API30_BIOMETRIC_OR_CRED");
        check(PrivacyModeLogic.selectAuthStrategy(35, PrivacyModeLogic.BIO_SUCCESS, false)
            == PrivacyModeLogic.AuthStrategy.UNAVAILABLE, "API 35 deviceSecure=false -> UNAVAILABLE");
        check(PrivacyModeLogic.selectAuthStrategy(33, PrivacyModeLogic.BIO_ERROR_NONE_ENROLLED, true)
            == PrivacyModeLogic.AuthStrategy.UNAVAILABLE, "API 33 NONE_ENROLLED -> UNAVAILABLE");
        check(PrivacyModeLogic.selectAuthStrategy(31, PrivacyModeLogic.BIO_ERROR_HW_UNAVAILABLE, true)
            == PrivacyModeLogic.AuthStrategy.UNAVAILABLE, "API 31 HW_UNAVAILABLE -> UNAVAILABLE");

        /* API 29 */
        check(PrivacyModeLogic.selectAuthStrategy(29, PrivacyModeLogic.BIO_SUCCESS, true)
            == PrivacyModeLogic.AuthStrategy.API29_BIOMETRIC_OR_CRED, "API 29 bio success -> API29_BIOMETRIC_OR_CRED");
        check(PrivacyModeLogic.selectAuthStrategy(29, PrivacyModeLogic.BIO_ERROR_NONE_ENROLLED, true)
            == PrivacyModeLogic.AuthStrategy.API29_KEYGUARD_FALLBACK, "API 29 PIN-only -> API29_KEYGUARD_FALLBACK");
        check(PrivacyModeLogic.selectAuthStrategy(29, PrivacyModeLogic.BIO_ERROR_NO_HARDWARE, true)
            == PrivacyModeLogic.AuthStrategy.API29_KEYGUARD_FALLBACK, "API 29 no bio hw + PIN -> API29_KEYGUARD_FALLBACK");
        check(PrivacyModeLogic.selectAuthStrategy(29, PrivacyModeLogic.BIO_ERROR_HW_UNAVAILABLE, true)
            == PrivacyModeLogic.AuthStrategy.API29_KEYGUARD_FALLBACK, "API 29 bio hw unavailable + PIN -> API29_KEYGUARD_FALLBACK");
        check(PrivacyModeLogic.selectAuthStrategy(29, PrivacyModeLogic.BIO_SUCCESS, false)
            == PrivacyModeLogic.AuthStrategy.UNAVAILABLE, "API 29 deviceSecure=false -> UNAVAILABLE");
        check(PrivacyModeLogic.selectAuthStrategy(29, PrivacyModeLogic.BIO_ERROR_NONE_ENROLLED, false)
            == PrivacyModeLogic.AuthStrategy.UNAVAILABLE, "API 29 no bio & no PIN -> UNAVAILABLE");

        /* API < 29 */
        check(PrivacyModeLogic.selectAuthStrategy(28, PrivacyModeLogic.BIO_SUCCESS, true)
            == PrivacyModeLogic.AuthStrategy.UNAVAILABLE, "API 28 -> UNAVAILABLE");
    }

    private static void testTimeoutStrictnessAndSummaryClassification() {
        /* 1. Strictness order: IMMEDIATE (0) < 1M (1) < 5M (2) < SCREEN_OFF_ONLY (3) */
        long[] ordered = {
            PrivacyModeLogic.TIMEOUT_IMMEDIATE,
            PrivacyModeLogic.TIMEOUT_1M,
            PrivacyModeLogic.TIMEOUT_5M,
            PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY
        };
        for (int i = 0; i < ordered.length; i++) {
            check(PrivacyModeLogic.timeoutStrictnessRank(ordered[i]) == i,
                "strictness rank for index " + i);
            for (int j = 0; j < ordered.length; j++) {
                boolean expectedRelaxed = j > i;
                check(PrivacyModeLogic.isTimeoutRelaxed(ordered[i], ordered[j]) == expectedRelaxed,
                    "isTimeoutRelaxed(" + ordered[i] + " -> " + ordered[j] + ") == " + expectedRelaxed);
            }
        }
        check(PrivacyModeLogic.timeoutStrictnessRank(12345L) == 1,
            "invalid timeout normalizes to 1m rank");

        /* 2. Global Settings summary classification */
        check(PrivacyModeLogic.classifySummary(false, true, PrivacyModeLogic.TIMEOUT_1M, false, false)
            == PrivacyModeLogic.SummaryState.OFF, "all off -> OFF");
        check(PrivacyModeLogic.classifySummary(false, true, PrivacyModeLogic.TIMEOUT_1M, true, false)
            == PrivacyModeLogic.SummaryState.SCREEN_PROTECTION, "screenSecure only -> SCREEN_PROTECTION");
        check(PrivacyModeLogic.classifySummary(false, false, PrivacyModeLogic.TIMEOUT_1M, true, true)
            == PrivacyModeLogic.SummaryState.SCREEN_PROTECTION, "screenSecure takes precedence over hideNotif");
        check(PrivacyModeLogic.classifySummary(false, true, PrivacyModeLogic.TIMEOUT_1M, false, true)
            == PrivacyModeLogic.SummaryState.HIDE_NOTIFICATIONS, "hideNotif only -> HIDE_NOTIFICATIONS");
        check(PrivacyModeLogic.classifySummary(true, false, PrivacyModeLogic.TIMEOUT_1M, true, false)
            == PrivacyModeLogic.SummaryState.NO_SCREEN_LOCK, "appLock without deviceSecure -> NO_SCREEN_LOCK");
        check(PrivacyModeLogic.classifySummary(true, true, PrivacyModeLogic.TIMEOUT_IMMEDIATE, false, false)
            == PrivacyModeLogic.SummaryState.LOCKED_IMMEDIATE, "appLock immediate -> LOCKED_IMMEDIATE");
        check(PrivacyModeLogic.classifySummary(true, true, PrivacyModeLogic.TIMEOUT_1M, false, false)
            == PrivacyModeLogic.SummaryState.LOCKED_1M, "appLock 1m -> LOCKED_1M");
        check(PrivacyModeLogic.classifySummary(true, true, PrivacyModeLogic.TIMEOUT_5M, false, false)
            == PrivacyModeLogic.SummaryState.LOCKED_5M, "appLock 5m -> LOCKED_5M");
        check(PrivacyModeLogic.classifySummary(true, true, PrivacyModeLogic.TIMEOUT_SCREEN_OFF_ONLY, false, false)
            == PrivacyModeLogic.SummaryState.LOCKED_SCREEN_OFF, "appLock screen-off -> LOCKED_SCREEN_OFF");
        check(PrivacyModeLogic.classifySummary(true, true, 999L, false, false)
            == PrivacyModeLogic.SummaryState.LOCKED_1M, "appLock invalid timeout -> LOCKED_1M");
    }
}
