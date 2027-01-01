package today.honkai.oronix.core;

import java.math.BigDecimal;

public final class GyroSpeedTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        check(GyroSpeed.MAX_STEP == 98 && GyroSpeed.DEFAULT_STEP == 18, "slider bounds");
        for (int i = 0; i <= 98; i++) {
            BigDecimal expected = BigDecimal.valueOf(10 + 5 * i, 2);
            float gain = GyroSpeed.fromStep(i);
            check(gain == expected.floatValue() && GyroSpeed.toStep(gain) == i, "step " + i);
            check((expected.stripTrailingZeros().toPlainString() + "×").equals(GyroSpeed.label(gain)), "label " + i);
        }
        check(GyroSpeed.fromStep(Integer.MIN_VALUE) == 0.1f && GyroSpeed.toStep(-1f) == 0, "lower");
        check(GyroSpeed.fromStep(Integer.MAX_VALUE) == 5f && GyroSpeed.toStep(6f) == 98, "upper");
        check(GyroSpeed.toStep(1.024f) == 18 && GyroSpeed.toStep(1.025f) == 19, "nearest step");
        check(GyroSpeed.clamp(1.237f) == 1.237f && "1.24×".equals(GyroSpeed.label(1.237f)), "raw gain");
        for (float bad : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            check(GyroSpeed.clamp(bad) == 1f && GyroSpeed.toStep(bad) == 18, "default " + bad);
        }
        System.out.println("GyroSpeedTest passed");
    }
}
