package today.honkai.oronix.display;

import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

/** In-window chrome. Only the controls are translucent, and showing tools never resizes them. */
final class PhoneGamepadOverlay extends FrameLayout {
    private final PhoneGamepadView pad;
    private final View handle;
    private final PhoneGamepadActions actions;

    PhoneGamepadOverlay(PhoneGamepadView pad) {
        super(pad.getContext());
        this.pad = pad;
        setFocusable(false);
        setMotionEventSplittingEnabled(true);
        addView(pad, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        handle = TouchpadTopBarView.buildGamepadHandle(getContext());
        handle.setOnClickListener(v -> setExpanded(true));
        addView(handle, topCenter());
        actions = new PhoneGamepadActions(getContext(), () -> setExpanded(false),
            this::showProfiles, this::editLayout);
        actions.setVisibility(GONE);
        addView(actions, topCenter());
    }

    private static LayoutParams topCenter() {
        return new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    }

    void syncTarget(int winId) {
        actions.syncTarget(winId);
    }

    void syncProfile(String name) {
        actions.syncProfile(name);
    }

    private void setExpanded(boolean expanded) {
        pad.cancelTouches();
        handle.setVisibility(expanded ? GONE : VISIBLE);
        actions.setVisibility(expanded ? VISIBLE : GONE);
    }

    private void showProfiles() {
        if (!isAttachedToWindow() || !collapse()) return;
        pad.showProfiles(this, handle);
    }

    private void editLayout() {
        if (!isAttachedToWindow() || actions.getVisibility() != VISIBLE) return;
        actions.setVisibility(GONE);
        pad.startEditing(this, handle);
    }

    boolean collapse() {
        if (actions.getVisibility() != VISIBLE) return false;
        setExpanded(false);
        return true;
    }
}
