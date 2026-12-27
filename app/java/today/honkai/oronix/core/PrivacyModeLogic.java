package today.honkai.oronix.core;

/**
 * Pure-JVM Privacy Mode state machine and policy logic.
 *
 * All time values are injected monotonically via {@code long nowMs} (e.g. elapsedRealtime)
 * with zero {@code android.*} dependencies so every transition and boundary is 100%
 * deterministic and host-testable.
 */
public final class PrivacyModeLogic {
    public static final long TIMEOUT_IMMEDIATE = 0L;
    public static final long TIMEOUT_1M = 60_000L;
    public static final long TIMEOUT_5M = 300_000L;
    public static final long TIMEOUT_SCREEN_OFF_ONLY = -1L;

    public static final long DEFAULT_RELOCK_TIMEOUT_MS = TIMEOUT_1M;
    public static final long MAX_EXTERNAL_INTENT_GRACE_MS = 120_000L;
    public static final long NO_TIMESTAMP = -1L;

    public static final long[] RELOCK_TIMEOUT_OPTIONS = {
        TIMEOUT_IMMEDIATE,
        TIMEOUT_1M,
        TIMEOUT_5M,
        TIMEOUT_SCREEN_OFF_ONLY
    };

    /* Pure-JVM mirrors of android.hardware.biometrics.BiometricManager.BIOMETRIC_* status codes. */
    public static final int BIO_SUCCESS = 0;
    public static final int BIO_STATUS_UNKNOWN = -1;
    public static final int BIO_ERROR_HW_UNAVAILABLE = 1;
    public static final int BIO_ERROR_NONE_ENROLLED = 11;
    public static final int BIO_ERROR_NO_HARDWARE = 12;
    public static final int BIO_ERROR_SECURITY_UPDATE_REQUIRED = 15;

    public enum AuthStrategy {
        API30_BIOMETRIC_OR_CRED,
        API29_BIOMETRIC_OR_CRED,
        API29_KEYGUARD_FALLBACK,
        UNAVAILABLE
    }

    public enum SummaryState {
        OFF,
        LOCKED_IMMEDIATE,
        LOCKED_1M,
        LOCKED_5M,
        LOCKED_SCREEN_OFF,
        NO_SCREEN_LOCK,
        SCREEN_PROTECTION,
        HIDE_NOTIFICATIONS
    }

    /**
     * Mutable lock-session state driven by Activity lifecycle, screen-off events,
     * external-intent grace windows, and device security reconciliation.
     */
    public static final class State {
        public boolean locked;
        public int startedActivities;
        public long backgroundedAtMs = NO_TIMESTAMP;
        public long externalIntentGraceUntilMs = NO_TIMESTAMP;

        /** Initializes cold-start lock state with anti-deadlock fallback when device has no lock screen. */
        public boolean initColdStart(boolean appLockEnabled, boolean deviceSecure) {
            boolean prev = locked;
            startedActivities = 0;
            backgroundedAtMs = NO_TIMESTAMP;
            externalIntentGraceUntilMs = NO_TIMESTAMP;
            locked = appLockEnabled && deviceSecure;
            return locked != prev;
        }

        /**
         * Grants a bounded external-intent (e.g. SAF picker / API 29 credential confirm) grace
         * window so returning to foreground does not trigger an immediate relock.
         */
        public void beginExternalIntentGrace(long nowMs) {
            beginExternalIntentGrace(nowMs, MAX_EXTERNAL_INTENT_GRACE_MS);
        }

        /** Grants a bounded external-intent grace window clamped to {@link #MAX_EXTERNAL_INTENT_GRACE_MS}. */
        public void beginExternalIntentGrace(long nowMs, long durationMs) {
            long base = Math.max(0L, nowMs);
            long clamped = Math.max(0L, Math.min(durationMs, MAX_EXTERNAL_INTENT_GRACE_MS));
            long until = base + clamped;
            externalIntentGraceUntilMs = until >= base ? until : Long.MAX_VALUE;
        }

        /** Clears any active external-intent grace window immediately. */
        public void clearExternalIntentGrace() {
            externalIntentGraceUntilMs = NO_TIMESTAMP;
        }

        /** Returns true iff an external-intent grace window is active at {@code nowMs}. */
        public boolean isInExternalIntentGrace(long nowMs) {
            return nowMs >= 0L
                && externalIntentGraceUntilMs != NO_TIMESTAMP
                && nowMs <= externalIntentGraceUntilMs;
        }

        /**
         * Evaluates whether the app should be considered locked right now, including
         * anti-deadlock release if device security was removed and lazy expiration of an
         * elapsed background relock timeout while no Activities are started.
         *
         * @return {@code true} if {@link #locked} changed as a result of evaluation.
         */
        public boolean evaluateLocked(long nowMs, boolean appLockEnabled,
                                      long relockTimeoutMs, boolean deviceSecure) {
            boolean prev = locked;
            if (!appLockEnabled || !deviceSecure) {
                locked = false;
                backgroundedAtMs = NO_TIMESTAMP;
                externalIntentGraceUntilMs = NO_TIMESTAMP;
                return locked != prev;
            }
            if (!locked && startedActivities == 0 && backgroundedAtMs != NO_TIMESTAMP) {
                if (!isInExternalIntentGrace(nowMs)
                        && isRelockTimeoutElapsed(backgroundedAtMs, nowMs, relockTimeoutMs)) {
                    locked = true;
                }
            }
            return locked != prev;
        }

        /**
         * Advances state when a tracked Activity enters {@code onStart}.
         * Switching between internal windows keeps {@code startedActivities > 0} and never locks.
         * Returning from background clears any external-intent grace immediately.
         *
         * @return {@code true} if {@link #locked} changed.
         */
        public boolean onActivityStarted(long nowMs, boolean appLockEnabled,
                                         long relockTimeoutMs, boolean deviceSecure) {
            boolean prev = locked;
            boolean returningFromBackground = (startedActivities == 0);
            startedActivities++;

            if (!appLockEnabled || !deviceSecure) {
                locked = false;
                backgroundedAtMs = NO_TIMESTAMP;
                externalIntentGraceUntilMs = NO_TIMESTAMP;
                return locked != prev;
            }

            if (returningFromBackground) {
                boolean inGrace = isInExternalIntentGrace(nowMs);
                /* External intent grace is single-use and always cleared upon returning to foreground. */
                externalIntentGraceUntilMs = NO_TIMESTAMP;
                long bgAt = backgroundedAtMs;
                backgroundedAtMs = NO_TIMESTAMP;
                if (!locked && bgAt != NO_TIMESTAMP && !inGrace
                        && isRelockTimeoutElapsed(bgAt, nowMs, relockTimeoutMs)) {
                    locked = true;
                }
            }
            return locked != prev;
        }

        /**
         * Advances state when a tracked Activity enters {@code onStop}.
         * Configuration-change / {@code recreate()} stops never record backgrounding or relock.
         *
         * @return {@code true} if {@link #locked} changed.
         */
        public boolean onActivityStopped(long nowMs, boolean appLockEnabled,
                                         long relockTimeoutMs, boolean deviceSecure,
                                         boolean changingConfigurations) {
            boolean prev = locked;
            if (startedActivities > 0) startedActivities--;

            if (!appLockEnabled || !deviceSecure) {
                locked = false;
                backgroundedAtMs = NO_TIMESTAMP;
                externalIntentGraceUntilMs = NO_TIMESTAMP;
                return locked != prev;
            }

            if (startedActivities == 0 && !changingConfigurations) {
                long ts = Math.max(0L, nowMs);
                backgroundedAtMs = ts;
                if (!locked && !isInExternalIntentGrace(ts)
                        && normalizeTimeoutMs(relockTimeoutMs) == TIMEOUT_IMMEDIATE) {
                    locked = true;
                }
            }
            return locked != prev;
        }

        /**
         * Handles {@code Intent.ACTION_SCREEN_OFF}.
         * Always invalidates any active external-intent grace window.
         *
         * @return {@code true} if {@link #locked} changed.
         */
        public boolean onScreenOff(boolean appLockEnabled, boolean lockOnScreenOff, boolean deviceSecure) {
            boolean prev = locked;
            externalIntentGraceUntilMs = NO_TIMESTAMP;
            if (!appLockEnabled || !deviceSecure) {
                locked = false;
                backgroundedAtMs = NO_TIMESTAMP;
                return locked != prev;
            }
            if (lockOnScreenOff) {
                locked = true;
            }
            return locked != prev;
        }

        /**
         * Reconciles state after settings change or device security change.
         * Disabling App Lock or removing device security unlocks immediately to prevent deadlock.
         *
         * @return {@code true} if {@link #locked} changed.
         */
        public boolean onPolicyChanged(boolean appLockEnabled, boolean deviceSecure) {
            boolean prev = locked;
            if (!appLockEnabled || !deviceSecure) {
                locked = false;
                backgroundedAtMs = NO_TIMESTAMP;
                externalIntentGraceUntilMs = NO_TIMESTAMP;
            }
            return locked != prev;
        }

        /**
         * Manually locks immediately when App Lock is enabled and device security is configured.
         *
         * @return {@code true} if {@link #locked} changed.
         */
        public boolean lockNow(boolean appLockEnabled, boolean deviceSecure) {
            boolean prev = locked;
            externalIntentGraceUntilMs = NO_TIMESTAMP;
            if (!appLockEnabled || !deviceSecure) {
                locked = false;
                backgroundedAtMs = NO_TIMESTAMP;
                return locked != prev;
            }
            locked = true;
            return locked != prev;
        }

        /**
         * Marks the current session unlocked after verified biometric/credential authentication.
         *
         * @return {@code true} if {@link #locked} changed.
         */
        public boolean onUnlocked() {
            boolean prev = locked;
            locked = false;
            backgroundedAtMs = NO_TIMESTAMP;
            externalIntentGraceUntilMs = NO_TIMESTAMP;
            return locked != prev;
        }
    }

    private PrivacyModeLogic() {}

    /** Normalizes persisted or user-supplied relock timeout to one of the 4 supported presets. */
    public static long normalizeTimeoutMs(long rawMs) {
        if (rawMs == TIMEOUT_IMMEDIATE
                || rawMs == TIMEOUT_1M
                || rawMs == TIMEOUT_5M
                || rawMs == TIMEOUT_SCREEN_OFF_ONLY) {
            return rawMs;
        }
        return DEFAULT_RELOCK_TIMEOUT_MS;
    }

    /**
     * Strictness rank for relock timeout presets (0 = strictest, 3 = most relaxed).
     * Needed because {@link #TIMEOUT_SCREEN_OFF_ONLY} ({@code -1L}) is numerically smaller than
     * {@link #TIMEOUT_IMMEDIATE} ({@code 0L}) despite being the most relaxed policy.
     */
    public static int timeoutStrictnessRank(long rawMs) {
        long norm = normalizeTimeoutMs(rawMs);
        if (norm == TIMEOUT_IMMEDIATE) return 0;
        if (norm == TIMEOUT_1M) return 1;
        if (norm == TIMEOUT_5M) return 2;
        return 3;
    }

    /** Returns true iff changing from {@code currentMs} to {@code nextMs} relaxes auto-lock strictness. */
    public static boolean isTimeoutRelaxed(long currentMs, long nextMs) {
        return timeoutStrictnessRank(nextMs) > timeoutStrictnessRank(currentMs);
    }

    /** Classifies the concise Global Settings right-hand summary state for Privacy Mode. */
    public static SummaryState classifySummary(boolean appLockEnabled, boolean deviceSecure,
                                               long relockTimeoutMs, boolean screenSecureEnabled,
                                               boolean hideNotificationsEnabled) {
        if (appLockEnabled) {
            if (!deviceSecure) return SummaryState.NO_SCREEN_LOCK;
            long norm = normalizeTimeoutMs(relockTimeoutMs);
            if (norm == TIMEOUT_IMMEDIATE) return SummaryState.LOCKED_IMMEDIATE;
            if (norm == TIMEOUT_5M) return SummaryState.LOCKED_5M;
            if (norm == TIMEOUT_SCREEN_OFF_ONLY) return SummaryState.LOCKED_SCREEN_OFF;
            return SummaryState.LOCKED_1M;
        }
        if (screenSecureEnabled) return SummaryState.SCREEN_PROTECTION;
        if (hideNotificationsEnabled) return SummaryState.HIDE_NOTIFICATIONS;
        return SummaryState.OFF;
    }

    /** Returns true iff background elapsed time meets or exceeds the configured relock timeout. */
    public static boolean isRelockTimeoutElapsed(long backgroundedAtMs, long nowMs, long relockTimeoutMs) {
        if (backgroundedAtMs == NO_TIMESTAMP) return false;
        long norm = normalizeTimeoutMs(relockTimeoutMs);
        if (norm == TIMEOUT_SCREEN_OFF_ONLY) return false;
        if (norm == TIMEOUT_IMMEDIATE) return true;
        if (nowMs < backgroundedAtMs) return false;
        return (nowMs - backgroundedAtMs) >= norm;
    }

    /**
     * Determines whether {@code WindowManager.LayoutParams.FLAG_SECURE} should be applied.
     * Preserved independently of device lock-screen availability (anti-deadlock never disables FLAG_SECURE).
     */
    public static boolean shouldApplyScreenSecure(boolean screenSecureEnabled, boolean isLockScreen) {
        return screenSecureEnabled || isLockScreen;
    }

    /** Determines whether notification details should be redacted and marked {@code VISIBILITY_SECRET}. */
    public static boolean shouldRedactNotifications(boolean hideNotificationsEnabled, boolean locked) {
        return hideNotificationsEnabled || locked;
    }

    /**
     * Determines whether sensitive export / diagnostics actions require identity verification.
     * Inactive when App Lock is off or when device security is absent (anti-deadlock).
     */
    public static boolean shouldGateExports(boolean appLockEnabled, boolean protectExportsEnabled,
                                            boolean deviceSecure) {
        return appLockEnabled && protectExportsEnabled && deviceSecure;
    }

    /** Determines whether {@code OronixDocumentsProvider} must hide roots and deny document access. */
    public static boolean shouldBlockDocumentsProvider(boolean appLockEnabled, boolean locked,
                                                       boolean deviceSecure) {
        return appLockEnabled && deviceSecure && locked;
    }

    /** Determines whether Aquicast must fail-closed and stop immediately upon lock. */
    public static boolean shouldStopCastOnLock(boolean appLockEnabled, boolean locked,
                                               boolean deviceSecure) {
        return appLockEnabled && deviceSecure && locked;
    }

    /** Determines whether enabling Aquicast requires the privacy warning dialog. */
    public static boolean shouldWarnOnCastStart(boolean appLockEnabled, boolean screenSecureEnabled) {
        return appLockEnabled || screenSecureEnabled;
    }

    /**
     * Selects the platform-native authentication strategy for Android API 29..35+ with zero AndroidX.
     *
     * <ul>
     *   <li>API 30+: {@code BiometricManager.canAuthenticate(BIOMETRIC_WEAK | DEVICE_CREDENTIAL)}
     *       covers both biometrics and PIN/pattern/password; requires {@code deviceSecure}.</li>
     *   <li>API 29: {@code BiometricManager.canAuthenticate()} checks biometrics only; when
     *       biometrics are unavailable/unenrolled but {@code deviceSecure} is true, falls back to
     *       {@code KeyguardManager.createConfirmDeviceCredentialIntent}.</li>
     *   <li>No device security (or API &lt; 29): {@link AuthStrategy#UNAVAILABLE} (anti-deadlock).</li>
     * </ul>
     */
    public static AuthStrategy selectAuthStrategy(int sdkInt, int biometricStatus, boolean deviceSecure) {
        if (!deviceSecure || sdkInt < 29) {
            return AuthStrategy.UNAVAILABLE;
        }
        if (sdkInt >= 30) {
            return biometricStatus == BIO_SUCCESS
                ? AuthStrategy.API30_BIOMETRIC_OR_CRED
                : AuthStrategy.UNAVAILABLE;
        }
        return biometricStatus == BIO_SUCCESS
            ? AuthStrategy.API29_BIOMETRIC_OR_CRED
            : AuthStrategy.API29_KEYGUARD_FALLBACK;
    }
}
