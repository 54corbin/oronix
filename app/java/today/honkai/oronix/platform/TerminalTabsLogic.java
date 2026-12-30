package today.honkai.oronix.platform;

import java.util.Arrays;

/** Pure-JVM ordered terminal tabs, including the permanent main tab (ID 0). */
public final class TerminalTabsLogic {
    public static final int MAX_TABS = 8;
    static final int RESUME_SELECTION = -1;

    /** PTY identity, independent of any Activity. Owner 0 is the instance terminal.
     * A CLI document owns itself and any shells opened inside that document. */
    static class Session {
        final int termId;
        final String instanceId;
        final int ownerTermId;
        volatile boolean exited;
        private boolean selected;

        Session(int termId, String instanceId, int ownerTermId) {
            this.termId = termId;
            this.instanceId = instanceId;
            this.ownerTermId = ownerTermId;
        }

        boolean isShellOf(String instance, int owner) {
            return termId != ownerTermId && ownerTermId == owner && instanceId.equals(instance);
        }

        boolean closesWith(int id) {
            return id > 0 && (termId == id || ownerTermId == id);
        }
    }

    // Run under the session registry lock. A removed or exited PTY must never be
    // relaunched from a stale Activity snapshot. Pending launches are still live.
    static TerminalTabsLogic restore(Iterable<? extends Session> sessions, String instance,
                                     int owner, int requestedTabId) {
        int[] ids = new int[MAX_TABS - 1];
        int count = 0;
        int selected = 0;
        for (Session session : sessions) {
            if (session.exited || !session.isShellOf(instance, owner)) continue;
            ids[count++] = session.termId;
            if (session.selected) selected = session.termId;
            if (count == ids.length) break;
        }
        TerminalTabsLogic tabs = new TerminalTabsLogic(ids, selected);
        tabs.select(requestedTabId);
        return tabs;
    }

    static void rememberSelection(Iterable<? extends Session> sessions, String instance,
                                  int owner, int selectedId) {
        for (Session session : sessions) {
            if (session.isShellOf(instance, owner)) session.selected = session.termId == selectedId;
        }
    }

    static boolean canAddShell(Iterable<? extends Session> sessions, String instance, int owner) {
        return restore(sessions, instance, owner, RESUME_SELECTION).size < MAX_TABS;
    }

    private final int[] tabIds = new int[MAX_TABS];
    private int size = 1;
    private int selectedId;

    public TerminalTabsLogic(int[] restoredIds, int selectedId) {
        if (restoredIds != null) {
            for (int id : restoredIds) {
                if (size == MAX_TABS) break;
                if (id > 0 && indexOf(id) < 0) tabIds[size++] = id;
            }
        }
        this.selectedId = indexOf(selectedId) >= 0 ? selectedId : 0;
    }

    public int[] ids() {
        return Arrays.copyOf(tabIds, size);
    }

    public int selectedId() {
        return selectedId;
    }

    public boolean add(int id) {
        if (id <= 0 || size == MAX_TABS || indexOf(id) >= 0) return false;
        tabIds[size++] = id;
        selectedId = id;
        return true;
    }

    public boolean select(int id) {
        if (indexOf(id) < 0) return false;
        selectedId = id;
        return true;
    }

    public boolean remove(int id) {
        int index = indexOf(id);
        if (index <= 0) return false;
        if (selectedId == id) selectedId = tabIds[index - 1];
        System.arraycopy(tabIds, index + 1, tabIds, index, size - index - 1);
        tabIds[--size] = 0;
        return true;
    }

    private int indexOf(int id) {
        for (int i = 0; i < size; i++) {
            if (tabIds[i] == id) return i;
        }
        return -1;
    }
}
