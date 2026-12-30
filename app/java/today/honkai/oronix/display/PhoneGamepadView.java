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
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            cancelTouches();
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) pad.cancel();
        int index = ev.getActionIndex();
        for (int i = 0; i < ev.getPointerCount(); i++) {
            int id = ev.getPointerId(i);
            int tool = ev.getToolType(i);
            if ((i == index && action == MotionEvent.ACTION_POINTER_UP)
                    || (tool != MotionEvent.TOOL_TYPE_FINGER && tool != MotionEvent.TOOL_TYPE_UNKNOWN)) {
                pad.up(id);
            } else if (i == index && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)) {
                if (!ModifierBarTouchBinder.isCanceledEvent(ev) && pad.down(id, ev.getX(i), ev.getY(i))) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                }
            } else {
                pad.move(id, ev.getX(i), ev.getY(i));
            }
        }
        pad.flush();
        invalidate();
        // Consume even empty space so another finger can land on a control without clicking the game.
        return true;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        for (Control c : CONTROLS) {
            Pad p = pad.pad(c);
            canvas.save();
            canvas.translate(p.x(), p.y());
            switch (c) {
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
        int text = active ? WELL : (face ? color : LIGHT);
        if (pad.isMinecraft()) {
            canvas.translate(0, -h * 0.28f);
            label(canvas, p.control.name(), text, h * (face ? 0.72f : 0.55f));
            canvas.translate(0, h * 0.73f);
            String action = actions[p.control.ordinal()];
            ink.setTextSize(h * 0.45f);
            label(canvas, action, text, ink.getTextSize() * Math.min(1f, w * 1.55f / ink.measureText(action)));
        } else {
            label(canvas, p.control.name(), text, h * (face ? 0.88f : menu ? 0.58f : 0.72f));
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
        label(canvas, p.control == Control.LEFT_STICK ? "L" : "R", p.pressed() ? WELL : LIGHT, r * 0.26f);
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
