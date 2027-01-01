package today.honkai.oronix.display;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.input.CapturedMouseController;
import today.honkai.oronix.input.ModifierBarTouchBinder;
import today.honkai.oronix.input.PhoneGamepadEditor;
import today.honkai.oronix.input.PhoneProfileStore;
import today.honkai.oronix.input.PhoneGamepadLogic;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;
import today.honkai.oronix.input.PhoneGamepadTarget;

/** Touch and gyro controls. Keyboard focus and physical mouse capture stay with the underlying surface. */
final class PhoneGamepadView extends View implements PhoneGamepadLogic.KeyboardMouse, Choreographer.FrameCallback {
    private static final int WELL = 0xFF0D131C;
    private static final int SURFACE = 0xFF1C2635;
    private static final int EDGE = 0xFF3B4C64;
    private static final int LIGHT = 0xFFDBE7F5;
    private static final int ACCENT = 0xFF76DBF6;
    private static final int GREEN = 0xFF8BE39B;
    private static final int AMBER = 0xFFFFD282;
    private static final Control[] CONTROLS = Control.values();
    private final PhoneGamepadSession session;
    private final PhoneGamepadLogic pad;
    private final PhoneGyroController gyro;
    private final PhoneTiltIndicator level = new PhoneTiltIndicator();
    private final PhoneGamepadEditor editor;
    private final Runnable mine;
    private final PhoneGamepadTools tools;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Choreographer frames = Choreographer.getInstance();
    private final String[] actions = new String[CONTROLS.length];
    private boolean aiming, visible, toolbarExpanded;
    private int alpha = 255;

    PhoneGamepadView(Activity context, GamepadServer.PhonePad slot, PhoneProfileStore store,
                     PhoneGamepadSession session) {
        super(context);
        this.session = session;
        pad = new PhoneGamepadLogic(slot, this, store.profiles(), store);
        gyro = new PhoneGyroController(this, slot, pad);
        tools = new PhoneGamepadTools(context, session, this, pad, store.writable());
        editor = pad.editor();
        mine = () -> {
            if (!pad.longPress()) return;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            invalidate();
        };
        actions[Control.A.ordinal()] = I18n.t(S.ext_mc_jump);
        actions[Control.B.ordinal()] = I18n.t(S.ext_mc_sneak);
        actions[Control.X.ordinal()] = I18n.t(S.ext_mc_swap);
        actions[Control.Y.ordinal()] = I18n.t(S.ext_mc_inventory);
        actions[Control.LT.ordinal()] = I18n.t(S.ext_mc_use);
        actions[Control.RT.ordinal()] = I18n.t(S.ext_mc_attack);
        actions[Control.HOTBAR.ordinal()] = I18n.t(S.ext_mc_items);
        actions[Control.L3.ordinal()] = I18n.t(S.ext_mc_sprint);
        actions[Control.R3.ordinal()] = I18n.t(S.ext_mc_pick);
        actions[Control.SELECT.ordinal()] = I18n.t(S.ext_mc_players);
        actions[Control.START.ordinal()] = I18n.t(S.ext_mc_menu);
        actions[Control.RIGHT_STICK.ordinal()] = I18n.t(S.ext_mc_look);
        actions[Control.CONFIRM.ordinal()] = I18n.t(S.ext_mc_confirm);
        if (isOverlay()) setAlpha(.62f);
        else setBackgroundColor(0xFF000000);
        setContentDescription(I18n.t(S.setsec_gamepad_phone_title));
        setFocusable(false);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setTextAlign(Paint.Align.CENTER);
        ink.setTypeface(Typeface.DEFAULT_BOLD);
    }

    private boolean isOverlay() { return session.mode == PhoneGamepadSession.Mode.OVERLAY; }

    void setTarget(int winId, String title, boolean focused) {
        long selection = editor.selectionVersion();
        String appKey = pad.appKey();
        WaylandWindowRegistry.WindowEntry entry = WaylandWindowRegistry.getWindowEntry(winId);
        // Read only authoritative launch metadata, not app keys guessed during icon lookup.
        PhoneGamepadTarget next = entry == null ? PhoneGamepadTarget.unidentified(winId, title)
            : PhoneGamepadTarget.identify(winId, title, entry.instanceId, entry.appId, entry.appKey);
        pad.setTarget(next, focused);
        // Invalidate the picker even when late identity data doesn't change the scheme. Keep live drafts.
        if (selection != editor.selectionVersion() || !editor.active() && !appKey.equals(pad.appKey())) tools.close();
        else if (editor.active()) tools.sync();
        syncGyro();
        invalidate();
    }

    void setToolbarExpanded(boolean expanded) {
        toolbarExpanded = expanded;
        cancelInputs();
        syncGyro();
    }

    void syncGyro() {
        gyro.setActive(visible && hasWindowFocus() && !toolbarExpanded && !tools.showing() && pad.acceptsGyro());
    }

    @Override public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        syncGyro();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        syncGyro();
    }

    String profileName() { return tools.profileName(); }
    void showGyroSpeed() { tools.showGyroSpeed(); }
    void showProfiles(FrameLayout parent, View handle) { tools.showProfiles(parent, handle); }
    void startEditing(FrameLayout parent, View handle) { tools.edit(parent, handle); }
    boolean cancelEditing() { return tools.close(); }

    String controlName(Pad p) {
        if (p == null) return null;
        if (p.original()) return anchorName(p.control);
        return p.label().isEmpty() ? p.binding().label() : p.label();
    }

    String anchorName(Control c) {
        if (c == null) return null;
        switch (c) {
            case LEFT_STICK: return pad.gamepad() ? I18n.t(S.ext_gamepad_left) : "WASD";
            case RIGHT_STICK: return I18n.t(S.ext_gamepad_right);
            case DPAD: return I18n.t(S.ext_gamepad_dpad);
            case HOTBAR: return I18n.t(S.ext_gamepad_hotbar);
            case LOOK_MODE: return I18n.t(S.pad_editor_mode);
            case LOOK_SPEED: return I18n.t(S.ext_gamepad_speed);
            default: return pad.isMinecraft() ? actions[c.ordinal()] : c.name();
        }
    }

    @Override public void key(int winId, int evdev, boolean down) {
        WaylandServer.key(winId, (int) SystemClock.uptimeMillis(), evdev, down ? 1 : 0, -1, -1);
    }

    @Override public void modifiers(int winId, int mask) {
        session.modifiers(winId, mask);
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

    @Override public void setMinePending(boolean pending) {
        if (pending) postDelayed(mine, ViewConfiguration.getLongPressTimeout());
        else removeCallbacks(mine);
    }

    @Override public void doFrame(long frameTimeNanos) {
        if (!aiming) return;
        pad.aimFrame(frameTimeNanos);
        if (aiming) frames.postFrameCallback(this);
    }

    private void cancelInputs() {
        pad.cancel();
        invalidate();
    }

    @Override protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        cancelInputs();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        pad.layout(w, h, getResources().getDisplayMetrics().density);
        if (editor.active()) tools.sync();
        syncGyro();
    }

    void deactivate() {
        visible = false;
        pad.cancel();
        gyro.setActive(false);
        tools.close();
    }

    @Override protected void onDetachedFromWindow() {
        deactivate();
        super.onDetachedFromWindow();
    }

    private static boolean isFinger(MotionEvent ev, int index) {
        int tool = ev.getToolType(index);
        return tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_UNKNOWN;
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (CapturedMouseController.isPhysicalMouseEvent(ev)) return editor.active() && isOverlay();
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            // A parent intercepting a finger stream should not interrupt a held tilt.
            pad.cancelTouches();
            invalidate();
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) pad.cancelTouches();
        Pad selected = editor.selected();
        boolean lifting = action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP;
        boolean landing = action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_DOWN;
        int index = lifting || landing ? ev.getActionIndex() : -1;
        // Establish the scroll midpoint, resume aim or click using this sample's other contacts,
        // independent of the order Android assigned to the pointer indices.
        for (int i = 0; i < ev.getPointerCount(); i++) {
            if (i == index) continue;
            int id = ev.getPointerId(i);
            if (isFinger(ev, i)) pad.move(id, ev.getX(i), ev.getY(i));
            else pad.release(id);
        }
        if (index >= 0) {
            int id = ev.getPointerId(index);
            if (!isFinger(ev, index) || ModifierBarTouchBinder.isCanceledEvent(ev)) {
                if (isOverlay() && !editor.active() && action == MotionEvent.ACTION_DOWN) return false;
                pad.release(id);
            } else if (lifting) {
                pad.lift(id, ev.getX(index), ev.getY(index));
            } else if (pad.down(id, ev.getX(index), ev.getY(index))) {
                if (!pad.isLookPointer(id)) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            } else if (isOverlay() && !editor.active() && action == MotionEvent.ACTION_DOWN) {
                // Let the application own gestures starting in empty space. Minecraft's
                // look plane claims them in down(). In the editor a miss clears selection
                // and must still update the sliders without tapping the game underneath.
                return false;
            }
        }
        if (action == MotionEvent.ACTION_UP) pad.cancelTouches();
        else pad.flush();
        if (selected != editor.selected()) tools.sync();
        invalidate();
        // Never hand off a drag or another contact mid-gesture, even outside the button.
        return true;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Pad area = pad.pad(Control.RIGHT_STICK);
        if (!isOverlay() && pad.hasLook() && !editor.active() && !area.pressed()) drawLook(canvas, area);
        if (pad.tiltVisible()) level.draw(canvas, pad, getWidth(), getHeight(), getResources().getDisplayMetrics().density);
        for (int i = 0; i < pad.count(); i++) {
            Pad p = pad.at(i);
            if (p.halfW() > 0 && p.halfH() > 0 && p != editor.selected()) drawControl(canvas, p, false);
        }
        if (editor.selected() != null) drawControl(canvas, editor.selected(), true);
        if (pad.hasLook() && area.pressed() && !pad.isScrolling()) drawLook(canvas, area);
    }

    private void drawControl(Canvas canvas, Pad p, boolean selected) {
        canvas.save();
        canvas.translate(p.x(), p.y());
        alpha = (editor.opacity(p) * 255 + 50) / 100;
        if (!p.original()) drawButton(canvas, p, ACCENT);
        else if (!pad.gamepad()) drawMinecraft(canvas, p);
        else switch (p.control) {
            case LEFT_STICK: case RIGHT_STICK: drawStick(canvas, p); break;
            case DPAD: drawHat(canvas, p); break;
            case A: drawButton(canvas, p, 0xFF68E3AA); break;
            case B: drawButton(canvas, p, 0xFFFF827D); break;
            case X: drawButton(canvas, p, 0xFF78B7FF); break;
            case Y: drawButton(canvas, p, 0xFFFFD071); break;
            default: drawButton(canvas, p, ACCENT); break;
        }
        alpha = 255;
        canvas.restore();
        if (selected) {
            float d = getResources().getDisplayMetrics().density;
            float r = p.halfH() + d;
            if (p.control == Control.HOTBAR) {
                float w = p.halfW() + d;
                canvas.drawRoundRect(p.x() - w, p.y() - r, p.x() + w, p.y() + r, r, r, line(ACCENT, 2*d));
            } else {
                canvas.drawCircle(p.x(), p.y(), r, line(ACCENT, 2*d));
            }
        }
    }

    private Paint fill(int color) {
        ink.setStyle(Paint.Style.FILL);
        ink.setColor((color & 0xFFFFFF) | (alpha << 24));
        return ink;
    }

    private Paint line(int color, float width) {
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(width);
        ink.setColor((color & 0xFFFFFF) | (alpha << 24));
        return ink;
    }

    private void label(Canvas canvas, String text, int color, float size) {
        ink.setTextSize(size);
        canvas.drawText(text, 0, -(ink.ascent() + ink.descent()) * 0.5f, fill(color));
    }

    private void drawButton(Canvas canvas, Pad p, int color) {
        boolean active = p.pressed(), face = color != ACCENT;
        drawKey(canvas, p.halfW(), active ? color : SURFACE, active || face ? color : EDGE,
            controlName(p), active ? WELL : (face ? color : LIGHT), face ? .88f : .72f);
    }

    private void drawKey(Canvas canvas, float r, int bg, int edge, String text, int color, float scale) {
        canvas.drawCircle(0, 0, r, fill(bg));
        canvas.drawCircle(0, 0, r, line(edge, r * .06f));
        float size = r * scale;
        if (text.length() == 1) {
            label(canvas, text, color, size);
            return;
        }
        ink.setTextSize(size);
        int split = text.indexOf(' ');
        if (split < 0) {
            label(canvas, text, color, size * Math.min(1f, r * 1.7f / ink.measureText(text)));
            return;
        }
        // Stack paired actions without allocating substrings on each frame.
        int next = split + (text.startsWith(" / ", split) ? 3 : 1);
        float width = Math.max(ink.measureText(text, 0, split), ink.measureText(text, next, text.length()));
        size = Math.min(r * .56f, size * r * 1.5f / width);
        ink.setTextSize(size);
        float center = -(ink.ascent() + ink.descent()) * .5f;
        canvas.drawText(text, 0, split, 0, center - size * .6f, fill(color));
        canvas.drawText(text, next, text.length(), 0, center + size * .6f, ink);
    }

    private void drawMinecraft(Canvas canvas, Pad p) {
        int color = LIGHT, bg = SURFACE;
        String text = actions[p.control.ordinal()];
        switch (p.control) {
            case LEFT_STICK: drawStick(canvas, p); return;
            case DPAD: drawHat(canvas, p); return;
            case HOTBAR: drawHotbarStick(canvas, p); return;
            case RT: color = 0xFFFFA491; bg = 0xFF3B211E; break;
            case LT: color = ACCENT; bg = 0xFF103044; break;
            case A: color = GREEN; bg = 0xFF153824; break;
            case CONFIRM: color = 0xFFC5B3FF; bg = 0xFF2A2344; break;
            case Y: color = AMBER; break;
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
        boolean active = p.pressed() || (p.control == Control.RT && pad.isMining());
        drawKey(canvas, p.halfW(), active ? color : bg, bg == SURFACE ? EDGE : color,
            text, active ? WELL : color, .68f);
    }

    private void drawHotbarStick(Canvas canvas, Pad p) {
        float w = p.halfW(), r = p.halfH(), travel = p.hotbarTravel();
        float offset = p.dx() * travel;
        canvas.drawRoundRect(-w, -r, w, r, r, r, fill(WELL));
        canvas.drawRoundRect(-w, -r, w, r, r, r, line(p.pressed() ? AMBER : EDGE, .05f*r));
        for (int side = -1; side <= 1; side += 2) {
            float end = side * travel;
            for (int i = 1; i < Pad.HOTBAR_NOTCHES; i++) {
                float x = end * i / Pad.HOTBAR_NOTCHES;
                if (Math.abs(x - offset) < r) continue;
                canvas.drawLine(x, -.13f*r, x, .13f*r, line(side * offset >= Math.abs(x) ? AMBER : EDGE, .08f*r));
            }
            if (Math.abs(end - offset) < 1.12f*r) continue;
            float tip = end + side * .16f*r, tail = end - side * .12f*r;
            canvas.drawLine(tail, -.30f*r, tip, 0, line(AMBER, .10f*r));
            canvas.drawLine(tip, 0, tail, .30f*r, ink);
        }
        canvas.translate(offset, 0);
        drawKey(canvas, .86f*r, p.pressed() ? AMBER : 0xFF211E19, AMBER,
            actions[Control.HOTBAR.ordinal()], p.pressed() ? WELL : AMBER, .64f);
    }

    private void drawLook(Canvas canvas, Pad p) {
        float w = 2*p.halfW(), h = 2*p.halfH();
        if (w <= 0 || h <= 0) return;
        boolean wide = w >= h;
        float r = Math.min(60 * getResources().getDisplayMetrics().density, Math.min(w, h) * .18f);
        canvas.save();
        if (p.pressed()) {
            canvas.translate(p.x() + (pad.isSwipeLook() ? p.dx() : pad.stickOriginX()),
                p.y() + (pad.isSwipeLook() ? p.dy() : pad.stickOriginY()));
        } else {
            canvas.translate(w * (wide ? .636f : .73f), h * (wide ? .415f : .37f));
        }
        if (!pad.isSwipeLook()) {
            canvas.drawCircle(0, 0, r, line(EDGE, r * .04f));
            canvas.drawCircle(pad.lookStickX() * r * .7f, pad.lookStickY() * r * .7f,
                r * .29f, fill(p.pressed() ? ACCENT : EDGE));
        } else {
            int tint = p.pressed() ? ACCENT : 0xFF8195AA;
            canvas.drawLine(-r * .2f, 0, r * .2f, 0, line(tint, r * .04f));
            canvas.drawLine(0, -r * .2f, 0, r * .2f, ink);
            if (!p.pressed()) {
                canvas.translate(0, r * .50f);
                String hint = actions[Control.RIGHT_STICK.ordinal()];
                String hold = pad.isMinecraft() ? I18n.t(S.ext_mc_hold) : "";
                ink.setTextSize(r * .25f);
                float width = Math.max(ink.measureText(hint), ink.measureText(hold));
                float size = r * .25f * Math.min(1f, (wide ? .32f : .41f) * w / width);
                label(canvas, hint, tint, size);
                canvas.translate(0, size * 1.4f);
                label(canvas, hold, tint, size);
            }
        }
        canvas.restore();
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
        String text = !pad.gamepad() ? "WASD" : p.control == Control.LEFT_STICK ? "L" : "R";
        label(canvas, text, p.pressed() ? WELL : LIGHT, r * (!pad.gamepad() ? .2f : .26f));
    }

    private void drawHat(Canvas canvas, Pad p) {
        float r = p.halfW();
        canvas.drawCircle(0, 0, r, fill(WELL));
        canvas.drawCircle(0, 0, r * 0.19f, fill(SURFACE));
        for (int i = 0; i < 4; i++) {
            boolean active = i == 0 ? p.dy() < 0 : i == 1 ? p.dx() > 0 : i == 2 ? p.dy() > 0 : p.dx() < 0;
            canvas.drawCircle(0, -r * 0.66f, r * 0.32f, fill(active ? ACCENT : SURFACE));
            line(active ? WELL : LIGHT, r * 0.055f);
            canvas.drawLine(-r * 0.12f, -r * 0.61f, 0, -r * 0.73f, ink);
            canvas.drawLine(0, -r * 0.73f, r * 0.12f, -r * 0.61f, ink);
            canvas.rotate(90f);
        }
    }
}
