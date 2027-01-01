package today.honkai.oronix.platform;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import today.honkai.oronix.core.GuestConfigLogic;

/** One session's actual display projection and the run admitted for each launch. */
final class WaylandSession {
    static final String SOCKET = GuestLaunchSpec.RUNTIME_GUEST_DIR + "/wayland-0";
    enum Binding { BUILTIN, CUSTOM, MISSING }

    final Binding binding;
    final long initialGeneration;
    // Android can deliver a desktop intent after the instance ID has been reused
    // without a compositor restart. Both identities must survive the intent boundary.
    private final String sessionId = UUID.randomUUID().toString();
    private final BooleanSupplier published;
    private final LongSupplier currentGeneration;
    private final LongSupplier ensureRunning;
    private long markerGeneration;

    WaylandSession(Binding binding, BooleanSupplier published, LongSupplier currentGeneration,
                   LongSupplier ensureRunning) {
        this.binding = binding;
        this.published = published;
        this.currentGeneration = currentGeneration;
        this.ensureRunning = ensureRunning;
        initialGeneration = binding == Binding.BUILTIN ? currentGeneration.getAsLong() : 0;
        markerGeneration = initialGeneration;
    }

    static Binding binding(String[] merged, boolean managedRuntime, boolean leased, String hostSocket) {
        boolean runtimeBound = SessionResourceStack.hasBindGuest(merged, GuestLaunchSpec.RUNTIME_GUEST_DIR);
        for (String raw : merged) {
            GuestConfigLogic.BindEntry bind = GuestConfigLogic.BindEntry.parse(raw);
            if (bind == null || !SOCKET.equals(bind.guest)) continue;
            if (!hostSocket.equals(bind.host)) return Binding.CUSTOM;
            return managedRuntime && leased && runtimeBound ? Binding.BUILTIN : Binding.MISSING;
        }
        return !managedRuntime && runtimeBound ? Binding.CUSTOM : Binding.MISSING;
    }

    // CUSTOM can mean just a user directory. Only an actual socket bind supplies an address.
    String defaultDisplay(String[] merged) {
        return binding != Binding.MISSING && SessionResourceStack.hasBindGuest(merged, SOCKET)
            ? "wayland-0" : null;
    }

    private static boolean externalDisplay(String instanceEnv, String appEnv) {
        Map<String, String> env = new HashMap<>();
        GuestConfigLogic.applyInstanceEnvDirectives(env, instanceEnv);
        GuestConfigLogic.applyInstanceEnvDirectives(env, appEnv);
        String wl = env.getOrDefault("WAYLAND_DISPLAY", "").trim();
        return !env.getOrDefault("DISPLAY", "").trim().isEmpty()
            || (!wl.isEmpty() && !"wayland-0".equals(wl) && !SOCKET.equals(wl));
    }

    final class Launch {
        final long generation;

        private Launch(long generation) { this.generation = generation; }

        String desktopId() { return WaylandSession.this.desktopId(generation); }

        boolean valid() {
            return generation == 0 ? published.getAsBoolean() : isCurrent(generation);
        }
    }

    Launch prepareApp(String instanceEnv, String appEnv) {
        if (!published.getAsBoolean()) return null;
        if (binding == Binding.CUSTOM || externalDisplay(instanceEnv, appEnv)) return new Launch(0);
        return prepareDesktop();
    }

    Launch prepareDesktop() {
        if (!published.getAsBoolean() || binding != Binding.BUILTIN) return null;
        long generation = ensureRunning.getAsLong();
        return isCurrent(generation) ? new Launch(generation) : null;
    }

    private String desktopId(long generation) { return sessionId + "/" + generation; }

    long resolveDesktop(String desktopId) {
        long generation = currentGeneration.getAsLong();
        return binding == Binding.BUILTIN && isCurrent(generation)
            && desktopId(generation).equals(desktopId) ? generation : 0;
    }

    boolean prepareTerminal() {
        if (!published.getAsBoolean()) return false;
        ensureRunning.getAsLong(); // Graphics are optional for a new PTY.
        return published.getAsBoolean();
    }

    boolean sameRun(long generation) {
        return generation > 0 && generation == currentGeneration.getAsLong();
    }

    boolean isCurrent(long generation) {
        return published.getAsBoolean() && sameRun(generation);
    }

    /** Startup, the publication callback and demand can race to refresh the same directory. */
    synchronized boolean refresh(long generation, Runnable syncMarkers) {
        if (binding != Binding.BUILTIN || markerGeneration == generation || !isCurrent(generation)) return false;
        syncMarkers.run();
        if (!isCurrent(generation)) return false;
        markerGeneration = generation;
        return true;
    }
}
