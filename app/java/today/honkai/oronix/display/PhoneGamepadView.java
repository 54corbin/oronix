package today.honkai.oronix.display;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.input.CapturedMouseController;
import today.honkai.oronix.input.ModifierBarTouchBinder;
import today.honkai.oronix.input.PhoneGamepadLogic;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** Touch-only overlay. Keyboard focus and physical mouse capture stay with the trackpad. */
final class PhoneGamepadView extends View implements PhoneGamepadLogic.KeyboardMouse, Choreographer.FrameCallback {
    private static final int WELL = 0xFF0D131C;
    private static final int SURFACE = 0xFF1C2635;
    private static final int EDGE = 0xFF3B4C64;
    private static final int LIGHT = 0xFFDBE7F5;
    private static final int ACCENT = 0xFF76DBF6;
    private static final int GREEN = 0xFF8BE39B;
    private static final int AMBER = 0xFFFFD282;
    private static final String[] SLOTS = {"1", "2", "3", "4", "5", "6", "7", "8", "9"};
    private static final Control[] CONTROLS = Control.values();
    private final PhoneGamepadLogic pad;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Choreographer frames = Choreographer.getInstance();
    private final String[] actions = new String[CONTROLS.length];
    private boolean aiming;

    PhoneGamepadView(Context context, PhoneGamepadLogic.Sink sink) {
        super(context);
        pad = new PhoneGamepadLogic(sink, this);
        actions[Control.A.ordinal()] = I18n.t(S.ext_mc_jump);
        actions[Control.B.ordinal()] = I18n.t(S.ext_mc_sneak);
        actions[Control.X.ordinal()] = I18n.t(S.ext_mc_swap);
        actions[Control.Y.ordinal()] = I18n.t(S.ext_mc_inventory);
        actions[Control.LT.ordinal()] = I18n.t(S.ext_mc_use);
        actions[Control.RT.ordinal()] = I18n.t(S.ext_mc_attack);
        actions[Control.LB.ordinal()] = I18n.t(S.ext_mc_previous);
        actions[Control.RB.ordinal()] = I18n.t(S.ext_mc_next);
        actions[Control.L3.ordinal()] = I18n.t(S.ext_mc_sprint);
        actions[Control.R3.ordinal()] = I18n.t(S.ext_mc_pick);
        actions[Control.SELECT.ordinal()] = I18n.t(S.ext_mc_players);
        actions[Control.START.ordinal()] = I18n.t(S.ext_mc_menu);
        actions[Control.RIGHT_STICK.ordinal()] = I18n.t(S.ext_mc_look);
        setBackgroundColor(0xFF000000);
        setContentDescription(I18n.t(S.setsec_ext_phone_gamepad_title));
        setFocusable(false);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setTextAlign(Paint.Align.CENTER);
        ink.setTypeface(Typeface.DEFAULT_BOLD);
    }

    void setTarget(int winId, String title, boolean focused) {
        pad.setTarget(winId, title, focused);
        invalidate();
    }

    boolean isMinecraft() { return pad.isMinecraft(); }

    void toggleMinecraft() {
        pad.toggleMinecraft();
        invalidate();
    }

    @Override public void key(int winId, int evdev, boolean down) {
        WaylandServer.key(winId, (int) SystemClock.uptimeMillis(), evdev, down ? 1 : 0, -1, -1);
    }

    @Override public void modifiers(int winId, int mask) {
        WaylandServer.setVirtualModifiers(winId, mask);
    }

    @Override public void button(int winId, int button, boolean down) {
        WaylandServer.pointerButtonAtCursor(winId, (int) SystemClock.uptimeMillis(), button, down);
    }

    @Override public void wheel(int winId, int steps) {
        WaylandServer.pointerAxisAtCursor(winId, (int) SystemClock.uptimeMillis(), steps * 15f, 0f, 0);
    }

    @Override public void move(int winId, float dx, float dy) {
        // The compositor sends raw relative motion under pointer lock and moves the cursor in menus.
        WaylandServer.pointerMoveDelta(winId, (int) SystemClock.uptimeMillis(), dx, dy);
    }

    @Override public void setAiming(boolean active) {
        aiming = active;
        if (active) frames.postFrameCallback(this);
        else frames.removeFrameCallback(this);
    }

    @Override public void doFrame(long frameTimeNanos) {
        if (!aiming) return;
        pad.aimFrame(frameTimeNanos);
        if (aiming) frames.postFrameCallback(this);
    }

    void cancelTouches() {
        pad.cancel();
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        pad.layout(w, h, getResources().getDisplayMetrics().density);
    }

    @Override protected void onDetachedFromWindow() {
        pad.cancel();
        super.onDetachedFromWindow();
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (CapturedMouseController.isPhysicalMouseEvent(ev)) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelTouches();
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) pad.cancel();
        int index = ev.getActionIndex();
        for (int i = 0; i < ev.getPointerCount(); i++) {
            int id = ev.getPointerId(i);
            int tool = ev.getToolType(i);
            if (tool != MotionEvent.TOOL_TYPE_FINGER && tool != MotionEvent.TOOL_TYPE_UNKNOWN) {
                pad.up(id);
            } else if (i == index && (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP)) {
                if (!ModifierBarTouchBinder.isCanceledEvent(ev)) pad.finishSwipe(id, ev.getX(i), ev.getY(i));
                pad.up(id);
            } else if (i == index && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)) {
                if (!ModifierBarTouchBinder.isCanceledEvent(ev) && pad.down(id, ev.getX(i), ev.getY(i))
                        && !pad.isLookPointer(id)) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                }
            } else {
                pad.move(id, ev.getX(i), ev.getY(i));
            }
        }
        if (action == MotionEvent.ACTION_UP) pad.cancel();
        else pad.flush();
        invalidate();
        // Consume even empty space so another finger can land on a control without clicking the game.
        return true;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        for (Control c : CONTROLS) {
            Pad p = pad.pad(c);
            if (p.halfW() <= 0 || p.halfH() <= 0) continue;
            canvas.save();
            canvas.translate(p.x(), p.y());
            if (pad.isMinecraft()) drawMinecraft(canvas, p);
            else switch (c) {
                case LEFT_STICK: case RIGHT_STICK: drawStick(canvas, p); break;
                case DPAD: drawHat(canvas, p); break;
                case A: drawButton(canvas, p, 0xFF68E3AA); break;
                case B: drawButton(canvas, p, 0xFFFF827D); break;
                case X: drawButton(canvas, p, 0xFF78B7FF); break;
                case Y: drawButton(canvas, p, 0xFFFFD071); break;
                default: drawButton(canvas, p, ACCENT); break;
            }
            canvas.restore();
        }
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

    private void label(Canvas canvas, String text, int color, float size) {
        ink.setTextSize(size);
        canvas.drawText(text, 0, -(ink.ascent() + ink.descent()) * 0.5f, fill(color));
    }

    private void drawButton(Canvas canvas, Pad p, int color) {
        float w = p.halfW(), h = p.halfH();
        boolean active = p.pressed(), face = color != ACCENT;
        boolean menu = p.control == Control.SELECT || p.control == Control.START;
        float r = w == h || menu ? h : h * 0.55f;
        canvas.drawRoundRect(-w, -h, w, h, r, r, fill(active ? color : SURFACE));
        canvas.drawRoundRect(-w, -h, w, h, r, r, line(active || face ? color : EDGE, h * 0.065f));
        label(canvas, p.control.name(), active ? WELL : (face ? color : LIGHT),
            h * (face ? 0.88f : menu ? 0.58f : 0.72f));
    }

    private void drawMinecraft(Canvas canvas, Pad p) {
        float w = p.halfW(), h = p.halfH();
        int color = LIGHT, bg = SURFACE;
        String text = actions[p.control.ordinal()];
        switch (p.control) {
            case LEFT_STICK: drawStick(canvas, p); return;
            case RIGHT_STICK: drawLook(canvas, p); return;
            case DPAD: drawHat(canvas, p); return;
            case HOTBAR: drawHotbar(canvas, p); return;
            case RT: color = 0xFFFFA491; bg = 0xFF3B211E; break;
            case LT: color = ACCENT; bg = 0xFF103044; break;
            case A: color = GREEN; bg = 0xFF153824; break;
            case Y: case LB: case RB: color = AMBER; break;
            case LOOK_MODE:
                text = I18n.t(pad.isSwipeLook() ? S.ext_mc_swipe : S.ext_mc_stick);
                color = ACCENT;
                break;
            case LOOK_SPEED:
                text = pad.lookSpeed() == 1f ? "1×" : pad.lookSpeed() < 1f ? "0.6×" : "1.5×";
                color = ACCENT;
                break;
            default: break;
        }
        float r = h * .36f;
        canvas.drawRoundRect(-w, -h, w, h, r, r, fill(p.pressed() ? color : bg));
        canvas.drawRoundRect(-w, -h, w, h, r, r, line(bg == SURFACE ? EDGE : color, h * .055f));
        float size = h * .68f;
        ink.setTextSize(size);
        label(canvas, text, p.pressed() ? WELL : color, size * Math.min(1f, w * 1.75f / ink.measureText(text)));
    }

    private void drawHotbar(Canvas canvas, Pad p) {
        float half = p.halfW() / 9, h = p.halfH(), r = Math.min(half, h) * .2f;
        canvas.translate(-8 * half, 0);
        for (int i = 0; i < SLOTS.length; i++) {
            boolean down = p.slot() == i + 1;
            float w = half - r * .42f;
            canvas.drawRoundRect(-w, -h, w, h, r, r, fill(down ? AMBER : 0xFF211E19));
            canvas.drawRoundRect(-w, -h, w, h, r, r, line(down ? LIGHT : 0xFF655435, r * .29f));
            label(canvas, SLOTS[i], down ? WELL : AMBER, Math.min(h * .82f, half));
            canvas.translate(half * 2, 0);
        }
    }

    private void drawLook(Canvas canvas, Pad p) {
        float w = p.halfW(), h = p.halfH(), r = Math.min(w, h);
        canvas.drawRoundRect(-w, -h, w, h, r * .16f, r * .16f, fill(WELL));
        canvas.drawRoundRect(-w, -h, w, h, r * .16f, r * .16f, line(p.pressed() ? ACCENT : EDGE, r * .016f));
        if (!pad.isSwipeLook()) {
            canvas.drawCircle(0, 0, r * .78f, line(EDGE, r * .025f));
            canvas.drawCircle(pad.lookStickX() * r * .54f, pad.lookStickY() * r * .54f,
                r * .25f, fill(p.pressed() ? ACCENT : EDGE));
            return;
        }
        if (p.pressed()) {
            float x = Math.max(-w + .12f*r, Math.min(w - .12f*r, p.dx()));
            float y = Math.max(-h + .12f*r, Math.min(h - .12f*r, p.dy()));
            canvas.translate(x, y);
        } else {
            canvas.translate(0, -r * .15f);
        }
        int tint = p.pressed() ? ACCENT : 0xFF8195AA;
        canvas.drawLine(-r * .1f, 0, r * .1f, 0, line(tint, r * .025f));
        canvas.drawLine(0, -r * .1f, 0, r * .1f, ink);
        if (!p.pressed()) {
            canvas.translate(0, r * .32f);
            label(canvas, actions[Control.RIGHT_STICK.ordinal()], tint, r * .16f);
        }
    }

    private void drawStick(Canvas canvas, Pad p) {
        float r = p.halfW();
        canvas.drawCircle(0, 0, r, fill(WELL));
        canvas.drawCircle(0, 0, r, line(p.pressed() ? ACCENT : EDGE, r * 0.027f));
        canvas.drawCircle(0, 0, r * 0.62f, line(SURFACE, r * 0.025f));
        for (int i = 0; i < 8; i++) {
            canvas.drawLine(0, -r * 0.92f, 0, -r * (i % 2 == 0 ? 0.79f : 0.86f), line(EDGE, r * 0.039f));
            canvas.rotate(45f);
        }
        canvas.translate(p.dx() * r * 0.62f, p.dy() * r * 0.62f);
        canvas.drawCircle(0, 0, r * 0.37f, fill(p.pressed() ? ACCENT : SURFACE));
        canvas.drawCircle(0, 0, r * 0.37f, line(p.pressed() ? LIGHT : EDGE, r * 0.027f));
        String text = pad.isMinecraft() ? "WASD" : p.control == Control.LEFT_STICK ? "L" : "R";
        label(canvas, text, p.pressed() ? WELL : LIGHT, r * (pad.isMinecraft() ? .2f : .26f));
    }

    private void drawHat(Canvas canvas, Pad p) {
        float r = p.halfW();
        canvas.drawCircle(0, 0, r, fill(WELL));
        canvas.drawCircle(0, 0, r * 0.19f, fill(SURFACE));
        for (int i = 0; i < 4; i++) {
            boolean active = i == 0 ? p.dy() < 0 : i == 1 ? p.dx() > 0 : i == 2 ? p.dy() > 0 : p.dx() < 0;
            canvas.drawRoundRect(-r * 0.30f, -r, r * 0.30f, -r * 0.32f,
                r * 0.10f, r * 0.10f, fill(active ? ACCENT : SURFACE));
            line(active ? WELL : LIGHT, r * 0.055f);
            canvas.drawLine(-r * 0.12f, -r * 0.61f, 0, -r * 0.73f, ink);
            canvas.drawLine(0, -r * 0.73f, r * 0.12f, -r * 0.61f, ink);
            canvas.rotate(90f);
        }
    }
}
