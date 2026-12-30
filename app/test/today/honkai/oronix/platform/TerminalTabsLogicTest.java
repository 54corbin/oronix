package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Arrays;
import today.honkai.oronix.platform.TerminalTabsLogic.Session;

public final class TerminalTabsLogicTest {
    private static int passed;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        passed++;
    }

    private static void state(TerminalTabsLogic tabs, int selected, int... ids) {
        check(Arrays.equals(ids, tabs.ids()), "IDs: expected " + Arrays.toString(ids)
                + ", got " + Arrays.toString(tabs.ids()));
        check(tabs.selectedId() == selected, "Selected ID: expected " + selected
                + ", got " + tabs.selectedId());
    }

    private static void testEmptyAndRestore() {
        state(new TerminalTabsLogic(null, 0), 0, 0);
        state(new TerminalTabsLogic(null, 9), 0, 0);
        state(new TerminalTabsLogic(new int[0], -1), 0, 0);
        state(new TerminalTabsLogic(new int[]{0, -1, Integer.MIN_VALUE, 0}, 0), 0, 0);
        int[] restored = {9, 0, -3, 2, 9, Integer.MAX_VALUE, 2, 0};
        TerminalTabsLogic tabs = new TerminalTabsLogic(restored, 2);
        state(tabs, 2, 0, 9, 2, Integer.MAX_VALUE);
        restored[0] = 100;
        int[] snapshot = tabs.ids();
        snapshot[0] = 100;
        snapshot[1] = -1;
        state(tabs, 2, 0, 9, 2, Integer.MAX_VALUE);
        check(tabs.ids() != tabs.ids(), "Each snapshot is independent");
        for (int selected : new int[]{-1, Integer.MIN_VALUE, 3}) {
            state(new TerminalTabsLogic(restored, selected), 0, 0, 100, 2, 9, Integer.MAX_VALUE);
        }
    }

    private static void testReentryWithoutBundle() {
        var sessions = Arrays.asList(new Session(9, "a", 0), new Session(2, "a", 0));
        TerminalTabsLogic.rememberSelection(sessions, "a", 0, 9);
        state(TerminalTabsLogic.restore(sessions, "a", 0, -1), 9, 0, 9, 2);
        state(TerminalTabsLogic.restore(sessions, "a", 0, 99), 9, 0, 9, 2);
        state(TerminalTabsLogic.restore(sessions, "a", 0, 2), 2, 0, 9, 2);
        state(TerminalTabsLogic.restore(sessions, "a", 0, 0), 0, 0, 9, 2);
        TerminalTabsLogic.rememberSelection(sessions, "a", 0, 0);
        state(TerminalTabsLogic.restore(sessions, "a", 0, -1), 0, 0, 9, 2);
    }

    private static void testSessionIsolationAndRemoval() {
        Session shared = new Session(1, "a", 0);
        Session child = new Session(4, "a", 3);
        var sessions = new ArrayList<>(Arrays.asList(shared, new Session(2, "b", 0),
                new Session(3, "a", 3), child, new Session(5, "a", 0)));
        TerminalTabsLogic.rememberSelection(sessions, "a", 0, 1);
        TerminalTabsLogic.rememberSelection(sessions, "b", 0, 2);
        TerminalTabsLogic.rememberSelection(sessions, "a", 3, 4);
        state(TerminalTabsLogic.restore(sessions, "a", 0, 4), 1, 0, 1, 5);
        state(TerminalTabsLogic.restore(sessions, "b", 0, -1), 2, 0, 2);
        state(TerminalTabsLogic.restore(sessions, "a", 3, -1), 4, 0, 4);

        check(!shared.closesWith(0), "Leaving the shared terminal does not close a shell");
        check(child.closesWith(3) && !shared.closesWith(3), "Closing a CLI document targets its shells only");
        sessions.removeIf(session -> session.closesWith(1));
        state(TerminalTabsLogic.restore(sessions, "a", 3, -1), 4, 0, 4);
        child.exited = true;
        state(TerminalTabsLogic.restore(sessions, "a", 0, 1), 0, 0, 5);
        state(TerminalTabsLogic.restore(sessions, "a", 3, 4), 0, 0);
        sessions.clear();
        state(TerminalTabsLogic.restore(sessions, "a", 0, 5), 0, 0);
    }

    private static void testAddAndSelect() {
        TerminalTabsLogic tabs = new TerminalTabsLogic(null, 0);
        for (int id : new int[]{0, -1, Integer.MIN_VALUE}) {
            check(!tabs.add(id), "Reject non-positive add");
            check(!tabs.select(id == 0 ? 1 : id), "Reject missing selection");
            state(tabs, 0, 0);
        }
        check(tabs.add(Integer.MAX_VALUE), "Accept maximum positive ID");
        state(tabs, Integer.MAX_VALUE, 0, Integer.MAX_VALUE);
        check(tabs.add(4), "Add selects new tab");
        state(tabs, 4, 0, Integer.MAX_VALUE, 4);
        check(!tabs.add(Integer.MAX_VALUE), "Reject duplicate without selecting it");
        check(!tabs.select(99), "Missing select leaves selection unchanged");
        state(tabs, 4, 0, Integer.MAX_VALUE, 4);
        check(tabs.select(0), "Select main tab");
        check(tabs.select(0), "Selecting current tab succeeds");
        state(tabs, 0, 0, Integer.MAX_VALUE, 4);
        check(tabs.select(Integer.MAX_VALUE), "Select existing extra tab");
        state(tabs, Integer.MAX_VALUE, 0, Integer.MAX_VALUE, 4);
    }

    private static void testCapacity() {
        check(TerminalTabsLogic.MAX_TABS == 8, "Capacity includes main tab");
        var sessions = new ArrayList<Session>();
        for (int i = 1; i <= 8; i++) sessions.add(new Session(i, "a", 0));
        state(TerminalTabsLogic.restore(sessions, "a", 0, 8), 0, 0, 1, 2, 3, 4, 5, 6, 7);
        check(!TerminalTabsLogic.canAddShell(sessions, "a", 0), "Stale UI cannot bypass live tab limit");
        check(TerminalTabsLogic.canAddShell(sessions, "b", 0), "Capacity belongs to the instance");
        sessions.remove(7);
        check(!TerminalTabsLogic.canAddShell(sessions, "a", 0), "Seven shells fill the instance terminal");
        sessions.get(0).exited = true;
        check(TerminalTabsLogic.canAddShell(sessions, "a", 0), "Exited shell frees its slot on reentry");
        int[] restored = {-1, 0, 7, 7, 6, 5, 0, 4, 3, 2, 1, 8, 9};
        state(new TerminalTabsLogic(restored, 1), 1, 0, 7, 6, 5, 4, 3, 2, 1);
        state(new TerminalTabsLogic(restored, 8), 0, 0, 7, 6, 5, 4, 3, 2, 1);
        TerminalTabsLogic tabs = new TerminalTabsLogic(null, 0);
        for (int id = 1; id < TerminalTabsLogic.MAX_TABS; id++) {
            check(tabs.add(id), "Add up to capacity");
            check(tabs.selectedId() == id, "Each add selects new tab");
        }
        check(!tabs.add(8), "Reject overflow");
        check(!tabs.add(3), "Reject duplicate at capacity");
        state(tabs, 7, 0, 1, 2, 3, 4, 5, 6, 7);
        check(tabs.remove(4), "Remove frees capacity");
        check(tabs.add(8), "Reuse capacity");
        state(tabs, 8, 0, 1, 2, 3, 5, 6, 7, 8);
    }

    private static void testRemove() {
        TerminalTabsLogic tabs = new TerminalTabsLogic(new int[]{8, 3, 6, 2}, 6);
        for (int id : new int[]{0, -1, Integer.MIN_VALUE, 99}) {
            check(!tabs.remove(id), "Cannot remove main or missing tab");
            state(tabs, 6, 0, 8, 3, 6, 2);
        }
        check(tabs.remove(8), "Remove unselected tab to left");
        state(tabs, 6, 0, 3, 6, 2);
        check(tabs.remove(6), "Remove selected middle tab");
        state(tabs, 3, 0, 3, 2);
        check(tabs.remove(2), "Remove unselected tab to right");
        state(tabs, 3, 0, 3);
        check(tabs.remove(3), "Remove selected first extra tab");
        state(tabs, 0, 0);
        check(!tabs.remove(3), "Repeated removal fails");
        check(!tabs.remove(0), "Main remains permanent");
        check(tabs.add(3), "Removed ID can be reused");
        check(tabs.add(9), "Add final tab");
        check(tabs.remove(9), "Remove selected last tab");
        state(tabs, 3, 0, 3);
        check(tabs.select(0), "Select main before closing extra");
        check(tabs.remove(3), "Close extra while main selected");
        state(tabs, 0, 0);
    }

    public static void main(String[] args) {
        testEmptyAndRestore();
        testReentryWithoutBundle();
        testSessionIsolationAndRemoval();
        testAddAndSelect();
        testCapacity();
        testRemove();
        System.out.println("TerminalTabsLogicTest: " + passed + " checks passed");
    }
}
