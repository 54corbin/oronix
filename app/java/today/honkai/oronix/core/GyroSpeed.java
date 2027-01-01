package today.honkai.oronix.core;

/** Only the slider uses steps. Preferences and backups retain continuous gain. */
public final class GyroSpeed {
    private static final int TICKS_PER_UNIT = 20;
    private static final int MIN_TICKS = 2;
    public static final int MAX_STEP = 5 * TICKS_PER_UNIT - MIN_TICKS;
    public static final int DEFAULT_STEP = TICKS_PER_UNIT - MIN_TICKS;

    private GyroSpeed() {}

    public static float clamp(float speed) {
        return Float.isFinite(speed) ? Math.max(0.1f, Math.min(5f, speed)) : 1f;
    }

    public static int toStep(float speed) {
        return Math.round(clamp(speed) * TICKS_PER_UNIT) - MIN_TICKS;
    }

    public static float fromStep(int step) {
        return (MIN_TICKS + Math.max(0, Math.min(MAX_STEP, step))) / (float) TICKS_PER_UNIT;
    }

    public static String label(float speed) {
        int hundredths = Math.round(clamp(speed) * 100);
        if (hundredths % 100 == 0) return hundredths / 100 + "×";
        return Float.toString(hundredths / 100f) + "×";
    }
}
