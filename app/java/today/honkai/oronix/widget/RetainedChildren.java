package today.honkai.oronix.widget;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Matches the children one render asks for with those the previous render left in a container.
 * A render takes items by key, places views in display order and ends with {@link #finish()}.
 * Views that stay in relative order are never detached, so their focus and animations survive.
 */
final class RetainedChildren<V> {
    interface Container<V> {
        int size();
        V get(int index);
        void insert(V view, int index);
        void remove(int from, int count);
    }

    private final Container<V> container;
    private Map<String, Object> previous = new HashMap<>();
    private Map<String, Object> current = new HashMap<>();
    private int cursor;

    /** The first render appends after the views already in {@code container}. */
    RetainedChildren(Container<V> container) {
        this.container = container;
        this.cursor = container.size();
    }

    /** The previous render's item for this type and key, or a new one. Repeated keys match by occurrence. */
    <T> T item(Class<T> type, String key, Supplier<T> create) {
        String typedKey = type.getName() + ':' + key;
        int occurrence = 0;
        while (current.containsKey(occurrence + ":" + typedKey)) occurrence++;
        String id = occurrence + ":" + typedKey;
        Object kept = previous.get(id);
        T item = kept != null ? type.cast(kept) : create.get();
        current.put(id, item);
        return item;
    }

    /** Makes {@code view} the next child. */
    void place(V view) {
        for (int i = cursor; i < container.size(); i++) {
            if (container.get(i) != view) continue;
            if (i > cursor) container.remove(cursor, i - cursor);
            cursor++;
            return;
        }
        container.insert(view, cursor++);
    }

    /** Drops the views and items this render did not ask for. */
    void finish() {
        int stale = container.size() - cursor;
        if (stale > 0) container.remove(cursor, stale);
        cursor = 0;
        previous = current;
        current = new HashMap<>();
    }
}
