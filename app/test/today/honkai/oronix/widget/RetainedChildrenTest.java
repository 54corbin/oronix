package today.honkai.oronix.widget;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

public final class RetainedChildrenTest {
    private static int passed;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }

    private static final class Item {
        final String key;
        Item(String key) { this.key = key; }
        @Override public String toString() { return key; }
    }

    /** Like a ViewGroup, refuses a view it already contains, and records which views were detached. */
    private static final class FakeContainer implements RetainedChildren.Container<Item> {
        final List<Item> views = new ArrayList<>();
        final List<Item> removed = new ArrayList<>();

        @Override public int size() { return views.size(); }
        @Override public Item get(int index) { return views.get(index); }
        @Override public void insert(Item view, int index) {
            if (views.contains(view)) throw new IllegalStateException(view + " already has a parent");
            views.add(index, view);
        }
        @Override public void remove(int from, int count) {
            List<Item> range = views.subList(from, from + count);
            removed.addAll(range);
            range.clear();
        }
    }

    private static List<Item> render(RetainedChildren<Item> children, String... keys) {
        List<Item> placed = new ArrayList<>();
        for (String key : keys) {
            Item item = children.item(Item.class, key, () -> new Item(key));
            children.place(item);
            placed.add(item);
        }
        children.finish();
        return placed;
    }

    private static void testUnchangedRenderTouchesNothing() {
        FakeContainer c = new FakeContainer();
        RetainedChildren<Item> children = new RetainedChildren<>(c);
        List<Item> first = render(children, "a", "b", "c");
        check(render(children, "a", "b", "c").equals(first), "same items");
        check(c.views.equals(first), "same views");
        check(c.removed.isEmpty(), "nothing detached");
    }

    private static void testInsertAndDeleteKeepNeighboursAttached() {
        FakeContainer c = new FakeContainer();
        RetainedChildren<Item> children = new RetainedChildren<>(c);
        List<Item> first = render(children, "a", "b", "c");
        List<Item> second = render(children, "x", "a", "y", "b", "c", "z");
        check(c.removed.isEmpty(), "inserting detaches nothing");
        check(second.get(1) == first.get(0) && second.get(3) == first.get(1), "neighbours reused");
        render(children, "a", "c");
        check(c.views.equals(Arrays.asList(first.get(0), first.get(2))), "deleted views gone");
        check(!c.removed.contains(first.get(0)) && !c.removed.contains(first.get(2)), "survivors stay attached");
    }

    private static void testRepeatedKeysAndTypes() {
        FakeContainer c = new FakeContainer();
        RetainedChildren<Item> children = new RetainedChildren<>(c);
        List<Item> first = render(children, "a", "a");
        check(first.get(0) != first.get(1), "repeated keys get separate items");
        check(render(children, "a", "a").equals(first), "repeated keys match by occurrence");
        check("text".equals(children.item(String.class, "a", () -> "text")), "types do not share keys");
        children.finish();
        check(c.views.isEmpty(), "empty render clears the container");
    }

    private static void testRemovedKeyStartsOver() {
        RetainedChildren<Item> children = new RetainedChildren<>(new FakeContainer());
        Item old = render(children, "a").get(0);
        render(children);
        check(render(children, "a").get(0) != old, "a returning key gets a new item");
    }

    private static void testFirstRenderAppends() {
        FakeContainer c = new FakeContainer();
        Item existing = new Item("existing");
        c.views.add(existing);
        RetainedChildren<Item> children = new RetainedChildren<>(c);
        Item added = new Item("added");
        children.place(added);
        check(c.views.equals(Arrays.asList(existing, added)), "first render appends");
    }

    private static void testRandomRenders() {
        Random random = new Random(7);
        FakeContainer c = new FakeContainer();
        RetainedChildren<Item> children = new RetainedChildren<>(c);
        for (int round = 0; round < 500; round++) {
            String[] keys = new String[random.nextInt(9)];
            for (int i = 0; i < keys.length; i++) keys[i] = String.valueOf((char) ('a' + random.nextInt(6)));
            List<Item> placed = render(children, keys);
            if (!c.views.equals(placed)) throw new AssertionError("round " + round + ": " + c.views + " != " + placed);
        }
        passed++;
    }

    public static void main(String[] args) {
        testUnchangedRenderTouchesNothing();
        testInsertAndDeleteKeepNeighboursAttached();
        testRepeatedKeysAndTypes();
        testRemovedKeyStartsOver();
        testFirstRenderAppends();
        testRandomRenders();
        System.out.println("RetainedChildrenTest: " + passed + " checks passed");
    }
}
