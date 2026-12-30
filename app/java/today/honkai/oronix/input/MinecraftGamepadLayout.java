package today.honkai.oronix.input;

import today.honkai.oronix.input.PhoneGamepadLogic.Control;

/** Shared drawing and hit regions. The right thumb can aim while an index finger holds mine/use. */
final class MinecraftGamepadLayout {
    private MinecraftGamepadLayout() {}

    static void arrange(PhoneGamepadLogic pad, int width, int height, float density) {
        if (width >= height) {
            float s = Math.min(density * 1.6f, Math.min(width / 660f, height / 310f));
            landscape(pad, width, height, s);
        } else {
            int handle = PhoneGamepadLogic.handleHeight(height, density);
            float s = Math.min(density * 1.6f, Math.min(width / 360f, (height - handle) / 540f));
            portrait(pad, width, height - handle, handle, s);
        }
    }

    private static void landscape(PhoneGamepadLogic p, float w, float h, float s) {
        // Two groups leave the central 10% clear for the toolbar handle. Keep distant controls
        // reachable on tablets and let the aiming surface absorb extra width on ultrawide phones.
        float extra = Math.min(h - 310*s, 146*s);
        float top = (h - 310*s - extra) * .65f;
        float row = top + 30*s;
        p.place(Control.RT, 78*s, row, 66*s, 23*s);
        p.place(Control.SELECT, 188*s, row, 36*s, 21*s);
        p.place(Control.START, 262*s, row, 30*s, 21*s);
        p.place(Control.Y, w - 252*s, row, 40*s, 21*s);
        p.place(Control.X, w - 178*s, row, 28*s, 21*s);
        p.place(Control.LT, w - 78*s, row, 66*s, 23*s);

        float middle = top + 154*s + extra/2;
        float inset = Math.min(32*s, (w - 660*s) * .18f);
        float radius = 76*s + extra * .08f;
        p.place(Control.LEFT_STICK, 96*s + inset, middle, radius, radius);
        float side = 236*s + inset;
        p.place(Control.L3, side, top + 82*s, 43*s, 20*s);
        p.place(Control.DPAD, side, middle, 43*s, 43*s);
        p.place(Control.B, side, top + 226*s + extra, 43*s, 20*s);

        float left = 293*s + inset, right = w - 112*s;
        p.place(Control.RIGHT_STICK, (left + right)/2, middle, (right - left)/2, 92*s + extra/2);
        float x = w - 58*s, step = 43*s + extra/3;
        p.place(Control.LOOK_MODE, x, top + 80*s, 46*s, 18*s);
        p.place(Control.LOOK_SPEED, x, top + 80*s + step, 46*s, 18*s);
        p.place(Control.R3, x, top + 80*s + 2*step, 46*s, 18*s);
        p.place(Control.A, x, top + 219*s + extra, 46*s, 27*s);

        float bottom = top + 278*s + extra;
        float bar = Math.min(270*s, w/2 - 118*s);
        p.place(Control.LB, w/2 - bar - 57*s, bottom, 47*s, 22*s);
        p.place(Control.HOTBAR, w/2, bottom, bar, 23*s);
        p.place(Control.RB, w/2 + bar + 57*s, bottom, 47*s, 22*s);
    }

    private static void portrait(PhoneGamepadLogic p, float w, float h, float handle, float s) {
        // Keep both thumbs on the same row, with action keys and the full-width hotbar below.
        float extra = Math.min(h - 540*s, 166*s);
        float top = handle + (h - 540*s - extra) * .70f;
        float row = top + 28*s;
        p.place(Control.SELECT, w*.14f, row, 39*s, 20*s);
        p.place(Control.START, w*.38f, row, 39*s, 20*s);
        p.place(Control.X, w*.62f, row, 39*s, 20*s);
        p.place(Control.Y, w*.86f, row, 39*s, 20*s);
        p.place(Control.RT, w*.26f, top + 83*s, 82*s, 26*s);
        p.place(Control.LT, w*.74f, top + 83*s, 82*s, 26*s);

        float middle = top + 210*s + extra/2;
        p.place(Control.LEFT_STICK, w*.245f, middle, 75*s, 75*s);
        p.place(Control.RIGHT_STICK, w*.73f, middle, w*.24f, 91*s + extra/2);
        float actions = top + 359*s + extra;
        p.place(Control.DPAD, w*.15f, actions, 45*s, 45*s);
        p.place(Control.L3, w*.40f, actions - 26*s, 36*s, 22*s);
        p.place(Control.B, w*.40f, actions + 26*s, 36*s, 22*s);
        p.place(Control.R3, w*.62f, actions - 26*s, 36*s, 22*s);
        p.place(Control.A, w*.62f, actions + 26*s, 36*s, 22*s);
        p.place(Control.LOOK_MODE, w*.855f, actions - 26*s, 41*s, 22*s);
        p.place(Control.LOOK_SPEED, w*.855f, actions + 26*s, 41*s, 22*s);
        p.place(Control.LB, w*.26f, actions + 80*s, 82*s, 22*s);
        p.place(Control.RB, w*.74f, actions + 80*s, 82*s, 22*s);
        p.place(Control.HOTBAR, w/2, actions + 138*s, w*.47f, 26*s);
    }
}
