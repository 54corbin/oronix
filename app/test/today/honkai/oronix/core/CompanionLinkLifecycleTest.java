package today.honkai.oronix.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import today.honkai.oronix.core.CompanionLinkLifecycle.Binding;
import today.honkai.oronix.core.CompanionLinkLifecycle.Operation;
import today.honkai.oronix.core.CompanionLinkLifecycle.Slot;

public final class CompanionLinkLifecycleTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class Session {
        final List<String> pending = new ArrayList<>();
        String host;
    }

    private static final class Link implements CompanionLinkLifecycle.Driver<Session> {
        final CompanionLinkLifecycle<Session> state = new CompanionLinkLifecycle<>(this);
        final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
        Binding binding;
        boolean enabled = true, accepts = true;
        String host;
        int unbinds, cancelled;
        Runnable timer;
        long delay;

        public boolean permitted() { return enabled; }
        public boolean hasDemand() { return host != null; }
        public void bind(Binding b) {
            check(binding == null, "overlapping system bindings");
            binding = b;
            if (!accepts) state.rejected(b);
        }
        public void unbind() {
            check(!Thread.holdsLock(state), "unbind under handoff lock");
            check(binding != null, "double release");
            binding = null;
            unbinds++;
        }
        public void connected(Session s) { s.host = host; }
        public void retired(Session old) {
            check(!Thread.holdsLock(state) && state.active() == null, "retired before detach");
            if (old != null) {
                cancelled += old.pending.size();
                old.pending.clear();
            }
        }
        public void post(Runnable task) { queue.add(task); }
        public void delay(Runnable task, long ms) {
            check(timer == null, "overlapping timers");
            timer = task;
            delay = ms;
        }
        public void cancel(Runnable task) {
            if (timer == task) timer = null;
        }
        void fire(long ms) {
            check(timer != null && delay == ms, "missing timer " + ms);
            Runnable task = timer;
            timer = null;
            task.run();
        }
        void next() throws Exception {
            Runnable task = queue.poll(2, TimeUnit.SECONDS);
            check(task != null, "missing main queue event");
            task.run();
        }
        FutureTask<Operation<Session>> request() throws Exception {
            FutureTask<Operation<Session>> task = new FutureTask<>(() -> state.acquire(30_000));
            Thread worker = new Thread(task);
            worker.setDaemon(true);
            worker.start();
            next();
            return task;
        }
        Session connect() {
            Session s = new Session();
            state.publish(state.connected(binding), s);
            return s;
        }
    }

    private static void disableWhileWaiting() throws Exception {
        Link l = new Link();
        FutureTask<Operation<Session>> first = l.request();
        Binding verifying = l.binding;
        l.enabled = false;
        l.state.reconcile();
        check(first.get(2, TimeUnit.SECONDS) == null, "disable must wake immediately");
        l.enabled = true;
        FutureTask<Operation<Session>> second = l.request();
        check(!l.state.mayBind(verifying) && l.state.mayBind(l.binding), "stale package check");
        Slot<Session> registering = l.state.connected(l.binding);
        l.state.disable();
        check(!l.state.owns(registering) && second.get(2, TimeUnit.SECONDS) == null,
            "disable left a registration or waiter live");
        FutureTask<Operation<Session>> third = l.request();
        l.state.publish(registering, new Session());
        Session live = l.connect();
        try (Operation<Session> op = third.get(2, TimeUnit.SECONDS)) {
            check(op.session() == live, "new request lost");
        }
    }

    private static void concurrentFailure() throws Exception {
        Link l = new Link();
        FutureTask<Operation<Session>> a = l.request(), b = l.request();
        l.state.rejected(l.binding);
        FutureTask<Operation<Session>> c = l.request();
        l.connect();
        check(a.get(2, TimeUnit.SECONDS) == null && b.get(2, TimeUnit.SECONDS) == null,
            "new request reset a previous failure");
        c.get(2, TimeUnit.SECONDS).close();
    }

    private static void promptKeepsDemand() throws Exception {
        Link l = new Link();
        l.host = "settings";
        l.state.reconcile();
        Session s = l.connect();
        l.host = null;
        l.state.reconcile();
        try (Operation<Session> op = l.state.acquire(0)) {
            check(op.attach(() -> s.pending.add("prompt")), "prompt did not attach");
            l.fire(5_000);
            check(l.state.active() == s && l.cancelled == 0, "idle interrupted prompt");
            s.pending.clear();
        }
        l.next();
        l.fire(5_000);
        check(l.unbinds == 1, "prompt completion retained binding");
    }

    private static void retireDuringAdmission() throws Exception {
        Link l = new Link();
        FutureTask<Operation<Session>> waiting = l.request();
        Session s = l.connect();
        check(l.timer == null, "gap between wakeup and admission");
        try (Operation<Session> op = waiting.get(2, TimeUnit.SECONDS);
                Operation<Session> pending = l.state.acquire(0)) {
            check(op.attach(() -> s.pending.add("call")), "live session rejected operation");
            l.state.lost(l.binding);
            check(!pending.attach(() -> s.pending.add("late")), "orphan waiter attached");
            check(l.cancelled == 1 && s.pending.isEmpty(), "wrong cleanup count");
            check(l.timer == null, "submitted RPC caused a reconnect");
        }
    }

    private static void lateRegistration() throws Exception {
        Link l = new Link();
        FutureTask<Operation<Session>> waiting = l.request();
        Binding b = l.binding;
        Slot<Session> stale = l.state.connected(b);
        l.state.disconnected(b);
        l.state.publish(stale, new Session());
        check(l.state.active() == null && l.binding == b, "stale reply survived disconnect");
        Session s = l.connect();
        l.state.publish(stale, null);
        try (Operation<Session> op = waiting.get(2, TimeUnit.SECONDS)) {
            check(op.session() == s && !l.state.owns(stale), "reconnected to wrong session");
        }
    }

    private static void failuresAndRetryBudget() throws Exception {
        Link l = new Link();
        l.accepts = false;
        check(l.request().get(2, TimeUnit.SECONDS) == null && l.unbinds == 1, "failed bind leaked");
        l.accepts = true;
        FutureTask<Operation<Session>> pending = l.request();
        Binding first = l.binding;
        for (long ms : new long[]{250, 500, 1000}) {
            l.state.lost(l.binding);
            l.fire(ms);
            l.state.lost(first);
        }
        l.state.lost(l.binding);
        check(pending.get(2, TimeUnit.SECONDS) == null && l.timer == null && l.unbinds == 5,
            "retry exhaustion did not terminate");
        pending = l.request();
        l.state.lost(l.binding);
        Runnable stale = l.timer;
        l.state.disable();
        stale.run();
        check(l.binding == null && l.timer == null && pending.get(2, TimeUnit.SECONDS) == null,
            "cancelled retry resurrected a binding");

        // A companion can accept registration but fail every initial status or host update.
        l.host = "settings";
        l.state.reconcile();
        for (long ms : new long[]{250, 500, 1000}) {
            Session old = l.connect();
            l.state.lost(l.binding);
            l.state.synced(old);
            l.fire(ms);
        }
        l.connect();
        l.state.lost(l.binding);
        check(l.binding == null && l.timer == null, "registration alone reset the retry budget");

        l.state.reconcile();
        l.state.lost(l.binding);
        l.fire(250);
        l.state.synced(l.connect());
        l.state.lost(l.binding);
        l.fire(250);
    }

    private static void replaceHost() {
        Link l = new Link();
        List<String> updates = new ArrayList<>();
        Runnable offline = () -> updates.add(l.host);
        l.state.refresh(offline);
        l.host = "desktop";
        l.state.refresh(offline);
        check(updates.size() == 2, "offline or connecting refresh was silent");
        l.host = null;
        l.state.reconcile();
        check(!l.state.mayBind(l.binding) && l.binding == null && l.timer == null,
            "verification woke companion after host left");
        l.host = "desktop";
        l.state.reconcile();
        Slot<Session> slot = l.state.connected(l.binding);
        l.host = "recorder";
        l.state.reconcile();
        Session s = new Session();
        l.state.publish(slot, s);
        check("recorder".equals(s.host), "published obsolete host");
        check(l.state.refresh(offline) == s, "refresh lost the active session");
        l.state.disconnected(l.binding);
        l.connect();
        check(!l.state.owns(slot), "old host callback still accepted");
        l.enabled = false;
        int before = l.unbinds;
        l.state.refresh(offline);
        check(l.unbinds == before + 1 && updates.size() == 2, "duplicate update on sync or unbind");
    }

    public static void main(String[] args) throws Exception {
        disableWhileWaiting();
        concurrentFailure();
        promptKeepsDemand();
        retireDuringAdmission();
        lateRegistration();
        failuresAndRetryBudget();
        replaceHost();
        System.out.println("CompanionLinkLifecycleTest: 7 groups passed");
    }
}
