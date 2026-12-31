package today.honkai.oronix.input;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Shows one host's IME state, its latest events and the reported caret on screen, and writes the
 * same to logcat. It exists only while the debug setting is on and never takes input.
 */
final class ImeDebugHud extends View {
    private static final String TAG = "OronixIme";
    private static final int EVENT_LINES = 8;

    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final ArrayDeque<String> events = new ArrayDeque<>();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint panel = new Paint();
    private final Paint caretPaint = new Paint();
    private final RectF caret = new RectF();
    private final float density;
    private String state = "";
    private boolean hasCaret;

    ImeDebugHud(Activity act) {
        super(act);
        density = getResources().getDisplayMetrics().density;
        text.setColor(0xFFE5E7EB);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(11 * density);
        panel.setColor(0xB3000000);
        caretPaint.setColor(0xFFFF4FD8);
        caretPaint.setStyle(Paint.Style.STROKE);
        caretPaint.setStrokeWidth(2 * density);
        setElevation(20 * density);
        ((ViewGroup) act.findViewById(android.R.id.content)).addView(this, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    void detach() {
        ((ViewGroup) getParent()).removeView(this);
    }

    void event(String what) {
        Log.d(TAG, what);
        if (events.size() == EVENT_LINES) events.removeFirst();
        events.addLast(clock.format(new Date()) + "  " + what);
        invalidate();
    }

    /** {@code caretInWindow} is null while the editor reports no caret. */
    void show(String lines, RectF caretInWindow) {
        if (!lines.equals(state)) {
            state = lines;
            Log.d(TAG, lines.replace('\n', ' '));
        }
        hasCaret = caretInWindow != null;
        if (hasCaret) {
            int[] at = new int[2];
            getLocationInWindow(at);
            caret.set(caretInWindow);
            caret.offset(-at[0], -at[1]);
        }
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (hasCaret) canvas.drawRect(caret, caretPaint);
        String[] lines = (state + "\n" + String.join("\n", events)).split("\n");
        float line = text.getFontSpacing();
        float pad = 6 * density;
        float width = 0;
        for (String s : lines) width = Math.max(width, text.measureText(s));
        float left = getWidth() - width - 2 * pad - 8 * density;
        float top = 72 * density;
        canvas.drawRect(left, top, left + width + 2 * pad, top + lines.length * line + 2 * pad, panel);
        float y = top + pad - text.ascent();
        for (String s : lines) {
            canvas.drawText(s, left + pad, y, text);
            y += line;
        }
    }
}
