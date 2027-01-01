package today.honkai.oronix.display;

import android.graphics.Canvas;
import android.graphics.Paint;
import today.honkai.oronix.input.PhoneGamepadLogic;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** Screen-space tilt relative to the calibrated pose. Never claims touch input. */
final class PhoneTiltIndicator {
    // Keep the game visible through the face. Only the moving cues need stronger contrast.
    private static final int CYAN = 0x906FEAFF;
    private static final int AMBER = 0x90FFBF52;
    private static final float SAFE = PhoneGamepadLogic.TILT_SAFE_FRACTION;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private long selection = -1;
    private int lastWidth, lastHeight;
    private float lastDensity, centerX, centerY, radius;

    PhoneTiltIndicator() {
        ink.setStrokeCap(Paint.Cap.ROUND);
    }

    void draw(Canvas canvas, PhoneGamepadLogic pad, int width, int height, float density) {
        // Controls only move on resize or profile selection. The live editor never shows the dial.
        if (selection != pad.editor().selectionVersion() || width != lastWidth || height != lastHeight
                || density != lastDensity) {
            selection = pad.editor().selectionVersion();
            lastWidth = width;
            lastHeight = height;
            lastDensity = density;
            place(pad, width, height, density);
        }
        if (radius > 0) drawDial(canvas, pad, centerX, centerY, radius);
    }

    private void place(PhoneGamepadLogic pad, int width, int height, float density) {
        radius = 0;
        float top = PhoneGamepadLogic.handleHeight(height, density) + 4 * density;
        float bottom = height * .38f;
        float max = Math.min(36 * density, Math.min(width * .11f, (bottom - top) * .5f));
        // Prefer the center column. Try smaller dials there before moving beside a custom key.
        // If the whole band is occupied, the player's controls take precedence.
        if (max < 1) return;
        for (int column = 0; column < 3; column++) {
            float x = width * .5f + (column == 0 ? 0 : column == 1 ? -2.3f : 2.3f) * max;
            for (int size = 0; size < 4; size++) {
                float r = max * (1 - size * .15f);
                for (float y = top + r; y + r <= bottom + .01f; y += r * .5f) {
                    if (!clear(pad, x, y, r + 2 * density)) continue;
                    centerX = x;
                    centerY = y;
                    radius = r;
                    return;
                }
            }
        }
    }

    private static boolean clear(PhoneGamepadLogic pad, float x, float y, float radius) {
        for (int i = 0; i < pad.count(); i++) {
            Pad p = pad.at(i);
            if (p.halfW() <= 0 || p.halfH() <= 0) continue;
            if (p.control == Control.RIGHT_STICK && pad.hasLook()) continue;
            // Round buttons are the zero-travel case of the hotbar capsule.
            float dx = Math.max(0, Math.abs(x - p.x()) - p.hotbarTravel());
            float dy = y - p.y(), gap = radius + p.halfH();
            if (dx * dx + dy * dy < gap * gap) return false;
        }
        return true;
    }

    private void drawDial(Canvas canvas, PhoneGamepadLogic pad, float x, float y, float r) {
        float tx = pad.tiltX(), ty = pad.tiltY(), power = pad.tiltPower();
        float length = (float) Math.sqrt(tx * tx + ty * ty);
        // Magnify the neutral zone to one third of travel without changing direction or speed.
        float travel = .72f * r, safe = travel / 3;
        float scale = length <= SAFE ? safe / SAFE
            : (safe + (travel - safe) * (length - SAFE) / (1 - SAFE)) / length;
        float px = x + tx * scale, py = y + ty * scale;
        int tint = power > 0 ? AMBER : CYAN;

        canvas.drawCircle(x, y, r, fill(0x1808121E));
        float rim = .92f * r;
        canvas.drawCircle(x, y, rim, line(0x5052677F, .075f * r));
        if (power > 0) {
            canvas.drawArc(x - rim, y - rim, x + rim, y + rim, -90, 360 * power,
                false, line(AMBER, .095f * r));
        }
        for (int side = -1; side <= 1; side += 2) {
            float a = side * .61f * r, b = side * .76f * r;
            canvas.drawLine(x + a, y, x + b, y, line(0x64839BB3, .045f * r));
            canvas.drawLine(x, y + a, x, y + b, ink);
        }
        canvas.drawCircle(x, y, safe, fill(0x20103748));
        canvas.drawCircle(x, y, safe, line(CYAN, .055f * r));
        canvas.drawLine(x, y, px, py, line(tint, .075f * r));
        canvas.drawCircle(px, py, .157f * r, fill(0x6008121E));
        canvas.drawCircle(px, py, .125f * r, fill(tint));
        canvas.drawCircle(px, py, .055f * r, fill(0xA0FFFFFF));
    }

    private Paint fill(int color) {
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(color);
        return ink;
    }

    private Paint line(int color, float width) {
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(width);
        ink.setColor(color);
        return ink;
    }
}
