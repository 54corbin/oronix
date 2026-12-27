package today.honkai.oronix.platform;

import java.util.Arrays;

/** Pure-JVM ordered terminal tabs, including the permanent main tab (ID 0). */
public final class TerminalTabsLogic {
    public static final int MAX_TABS = 8;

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
