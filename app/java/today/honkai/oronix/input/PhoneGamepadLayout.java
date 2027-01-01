package today.honkai.oronix.input;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.Map;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;
import today.honkai.oronix.input.PhoneGamepadLogic.Pad;

/** Sparse overrides for one orientation and controller mode. */
public final class PhoneGamepadLayout {
    public static final int MIN_SIZE = 50, MAX_SIZE = 180;
    public static final int MIN_OPACITY = 30, MAX_OPACITY = 100;
    private static final int MAX_LENGTH = 4096;
    private static final class Setting {
        float x = -1, y = -1;
        int size = 100, opacity = 100;
    }

    private final Map<String, Setting> settings = new LinkedHashMap<>();

    /** NAME,size,opacity[,x,y]. Reject a malformed record without losing its neighbors. */
    public static PhoneGamepadLayout parse(String text) {
        return parse(text, null);
    }

    /** New records must be canonical and contain only IDs in this profile. Legacy ones are salvaged. */
    static PhoneGamepadLayout parse(String text, Set<String> ids) {
        PhoneGamepadLayout layout = new PhoneGamepadLayout();
        if (ids == null && (text == null || text.length() > MAX_LENGTH)) return layout;
        if (text.length() > 16384) throw new IllegalArgumentException("Layout size");
        for (String record : text.split(";")) {
            String[] fields = record.split(",", -1);
            if (fields.length != 3 && fields.length != 5) continue;
            try {
                String c = fields[0];
                if (ids == null) Control.valueOf(c);
                else if (!ids.contains(c)) throw new IllegalArgumentException("Missing control");
                int size = Integer.parseInt(fields[1]);
                int opacity = Integer.parseInt(fields[2]);
                if (size < MIN_SIZE || size > MAX_SIZE || opacity < MIN_OPACITY || opacity > MAX_OPACITY) continue;
                Setting s = new Setting();
                if (fields.length == 5) {
                    s.x = Float.parseFloat(fields[3]);
                    s.y = Float.parseFloat(fields[4]);
                    if (!(s.x >= 0 && s.x <= 1 && s.y >= 0 && s.y <= 1)) continue;
                }
                s.size = size;
                s.opacity = opacity;
                layout.settings.put(c, s);
            } catch (IllegalArgumentException ignored) {
                // Unknown control or invalid number.
            }
        }
        if (ids != null && !text.equals(layout.encode())) throw new IllegalArgumentException("Invalid layout");
        return layout;
    }

    void retain(Set<String> ids) { settings.keySet().retainAll(ids); }

    PhoneGamepadLayout copy() {
        PhoneGamepadLayout copy = new PhoneGamepadLayout();
        settings.forEach((id, s) -> {
            Setting target = copy.edit(id);
            target.x = s.x;
            target.y = s.y;
            target.size = s.size;
            target.opacity = s.opacity;
        });
        return copy;
    }

    public String encode() {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, Setting> entry : settings.entrySet()) {
            Setting s = entry.getValue();
            if (s.x < 0 && s.size == 100 && s.opacity == 100) continue;
            if (out.length() != 0) out.append(';');
            out.append(entry.getKey()).append(',').append(s.size).append(',').append(s.opacity);
            if (s.x >= 0) out.append(',').append(s.x).append(',').append(s.y);
        }
        return out.toString();
    }

    public void reset() { settings.clear(); }
    public void reset(String c) { settings.remove(c); }

    private Setting edit(String c) { return settings.computeIfAbsent(c, key -> new Setting()); }

    void copyStyle(String from, String to) {
        Setting source = settings.get(from);
        if (source == null) return;
        Setting copy = edit(to);
        copy.size = source.size;
        copy.opacity = source.opacity;
    }

    public void move(String c, float xFraction, float yFraction) {
        if (!Float.isFinite(xFraction) || !Float.isFinite(yFraction)) return;
        Setting s = edit(c);
        s.x = Math.max(0, Math.min(1, xFraction));
        s.y = Math.max(0, Math.min(1, yFraction));
    }

    public void setSize(String c, int percent) { edit(c).size = Math.max(MIN_SIZE, Math.min(MAX_SIZE, percent)); }
    public int size(String c) {
        Setting s = settings.get(c);
        return s == null ? 100 : s.size;
    }

    public void setOpacity(String c, int percent) { edit(c).opacity = Math.max(MIN_OPACITY, Math.min(MAX_OPACITY, percent)); }
    public int opacity(String c) {
        Setting s = settings.get(c);
        return s == null ? 100 : s.opacity;
    }

    /** Call once after each default arrangement. Screen constraints never change saved preferences. */
    public void apply(PhoneGamepadLogic pad, int width, int height, float density) {
        if (width <= 0 || height <= 0 || settings.isEmpty()) return;
        if (!Float.isFinite(density) || density <= 0) density = 1;
        int handleW = PhoneGamepadLogic.handleWidth(width, height, density);
        int bottom = PhoneGamepadLogic.handleHeight(height, density);
        if (handleW == 0) bottom = 0;
        float side = (width - handleW) / 2f;
        for (int i = 0; i < pad.count(); i++) {
            Pad p = pad.at(i);
            if (p.halfW() <= 0 || p.halfH() <= 0) continue;
            Setting s = settings.get(p.id);
            if (s == null || (s.x < 0 && s.size == 100)) continue;

            // Fit uniformly in the largest feasible region: beside or below the handle.
            float w = 2 * p.halfW(), h = 2 * p.halfH();
            float beside = Math.min(side / w, height / h);
            float below = Math.min(width / w, (height - bottom) / h);
            float scale = Math.min(s.size / 100f, Math.max(beside, below));
            float rx = p.halfW() * scale, ry = p.halfH() * scale;
            float x = Math.max(rx, Math.min(width - rx, s.x < 0 ? p.x() : s.x * width));
            float y = Math.max(ry, Math.min(height - ry, s.y < 0 ? p.y() : s.y * height));
            if (bottom > 0 && y - ry < bottom && x + rx > side && x - rx < width - side) {
                float edge = x <= width / 2f ? side - rx : width - side + rx;
                if (scale <= beside && (scale > below || Math.abs(edge - x) < bottom + ry - y)) {
                    x = edge;
                } else {
                    y = bottom + ry;
                }
            }
            p.place(x, y, rx, ry);
        }
    }
}
