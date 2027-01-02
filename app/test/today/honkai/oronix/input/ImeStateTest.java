package today.honkai.oronix.input;

import today.honkai.oronix.input.ImeState.Intent;
import today.honkai.oronix.input.ImeState.Keyboard;
import today.honkai.oronix.input.ImeState.Level;

public final class ImeStateTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static ImeEditor editor(int session, int serial, byte[] text, int width) {
        return new ImeEditor(1, session, serial, 0, 0, text, 0, 0, 1, 0, 0, width, 20, width, 20);
    }

    private static ImeState on(ImeState s, ImeEditor e, Keyboard keys) {
        return s.update(1, e, false, keys, true);
    }

    public static void main(String[] args) {
        ImeState idle = new ImeState();
        ImeEditor a = editor(1, 1, new byte[0], 1), b = editor(2, 1, new byte[0], 1);

        Level[] want = { Level.SHOW, Level.DIRECT, Level.BRIDGE, Level.BRIDGE, Level.SHOW };
        for (Keyboard k : Keyboard.values()) {
            check(on(idle, a, k).level() == want[k.ordinal()], "editor level " + k);
            check(on(idle, null, k).level() == Level.DIRECT, "no editor " + k);
            check(on(idle, a, k).request(true).level() == Level.SHOW, "explicit show " + k);
        }
        check(idle.request(true).level() == Level.DIRECT, "no window, no panel");
        check(idle.update(1, a, false, Keyboard.TOUCH, false).level() == Level.BRIDGE, "auto show off");
        check(idle.update(1, null, true, Keyboard.BRIDGE, true).level() == Level.BRIDGE, "x11 with keyboard");
        check(idle.update(1, null, true, Keyboard.TOUCH, true).level() == Level.DIRECT, "x11 on touch");

        ImeState shown = on(idle, a, Keyboard.TOUCH).withVisible(true);
        ImeState closed = shown.panelClosed();
        check(closed.level() == Level.BRIDGE && closed.showButton(true), "dismissal stays bound");
        check(on(closed, editor(1, 2, new byte[]{65}, 1), Keyboard.TOUCH).level() == Level.BRIDGE,
            "typing does not undo a dismissal");
        check(closed.request(true).level() == Level.SHOW, "reopen the same field");
        check(on(closed, b, Keyboard.TOUCH).level() == Level.SHOW, "another field starts over");
        check(on(closed, null, Keyboard.TOUCH).level() == Level.DIRECT, "a dismissal binds nothing");

        ImeState manual = shown.request(true);
        check(on(manual, b, Keyboard.TOUCH).intent == Intent.SHOW, "show follows the next field");
        check(on(manual, null, Keyboard.TOUCH).level() == Level.DIRECT, "show ends with the field");
        check(on(manual, a, Keyboard.BRIDGE).level() == Level.BRIDGE, "attaching a keyboard resets");
        check(manual.update(2, null, false, Keyboard.TOUCH, true).intent == Intent.AUTO, "window change resets");
        check(manual.pause().intent == Intent.AUTO && closed.pause() == closed, "pause drops only show");

        ImeState bar = on(idle, a, Keyboard.BRIDGE_PANEL).withVisible(true).panelClosed();
        check(bar.level() == Level.SHOW && bar.intent == Intent.AUTO, "candidate bar closing is not a dismissal");

        ImeState composing = on(idle, a, Keyboard.DIRECT).request(true).withVisible(true).panelClosed();
        check(composing.level() == Level.SHOW, "a requested binding outlives the candidate bar");

        ImeState terminal = on(idle, null, Keyboard.TOUCH).request(true);
        check(terminal.isBound() && terminal.withVisible(true).panelClosed().intent == Intent.AUTO,
            "terminal panel closes back to direct");

        ImeState item = on(idle, editor(1, 1, null, 60), Keyboard.TOUCH);
        check(item.level() == Level.BRIDGE, "item view does not show");
        check(on(item, a, Keyboard.TOUCH).level() == Level.SHOW, "surrounding text proves an editor");
        ImeState bare = on(idle, editor(1, 1, null, 1), Keyboard.TOUCH);
        check(on(bare, editor(1, 2, null, 60), Keyboard.TOUCH).level() == Level.SHOW,
            "a wide cursor does not demote a live editor");

        check(shown.needsRestart(idle) && !closed.needsRestart(shown), "dismissal keeps the connection");
        check(on(shown, b, Keyboard.TOUCH).needsRestart(shown), "new field needs a connection");
        check(on(shown, editor(1, 2, new byte[0], 1), Keyboard.TOUCH).hasNewCommit(shown), "serial marks a commit");

        check(idle.toString().equals("win 0 | no editor\nkeyboard TOUCH | intent AUTO | level DIRECT | panel hidden"),
            "idle description");
        check(closed.toString().equals("win 1 | editor 1/1 hint 0x0 purpose 0 text 0 sel 0..0 caret 0,0 1x20\n"
            + "keyboard TOUCH | intent HIDE | level BRIDGE | panel hidden"), "dismissed description");
        check(item.toString().startsWith("win 1 | editor 1/1 hint 0x0 purpose 0 no text caret 0,0 60x20 item view\n"),
            "item view description");
        System.out.println("ImeStateTest: OK");
    }
}
