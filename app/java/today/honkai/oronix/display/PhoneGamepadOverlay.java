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
            this::toggleMinecraft, this::editLayout);
        actions.setVisibility(GONE);
        addView(actions, topCenter());
    }

    private static LayoutParams topCenter() {
        return new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    }

    void syncTarget(int winId) {
        actions.syncMinecraft(pad.isMinecraft(), winId > 0);
    }

    private void setExpanded(boolean expanded) {
        pad.cancelTouches();
        handle.setVisibility(expanded ? GONE : VISIBLE);
        actions.setVisibility(expanded ? VISIBLE : GONE);
    }

    private void toggleMinecraft() {
        if (actions.getVisibility() != VISIBLE) return;
        pad.toggleMinecraft();
        actions.syncMinecraft(pad.isMinecraft(), true);
        setExpanded(false);
    }

    private void editLayout() {
        if (actions.getVisibility() != VISIBLE) return;
        actions.setVisibility(GONE);
        pad.startEditing(this, handle);
    }

    boolean collapse() {
        if (actions.getVisibility() != VISIBLE) return false;
        setExpanded(false);
        return true;
    }
}
