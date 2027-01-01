package today.honkai.oronix.input;

import java.util.Locale;
import today.honkai.oronix.input.PhoneGamepadEditor.Profile;

/** A live window, its optional persistent identity and the fallback preset. Never retain its title. */
public final class PhoneGamepadTarget {
    final int winId;
    final String key, label;
    final Profile preset;

    private PhoneGamepadTarget(int window, String key, String label, Profile preset) {
        this.winId = window;
        this.key = key;
        this.label = label;
        this.preset = preset;
    }

    public static PhoneGamepadTarget unidentified(int window, String title) {
        return new PhoneGamepadTarget(window, "", "", detect(window, title));
    }

    private static Profile detect(int window, String title) {
        return window > 0 && MinecraftGamepadLogic.matches(title) ? Profile.MINECRAFT : Profile.STANDARD;
    }

    public static PhoneGamepadTarget identify(int window, String title, String instance,
                                              String appId, String launchKey) {
        if (window <= 0 || instance == null || instance.isEmpty() || instance.indexOf(':') >= 0) {
            return unidentified(window, title);
        }
        Profile preset = detect(window, title);
        // The existing narrow client detector distinguishes the game from its Java launcher.
        if (preset == Profile.MINECRAFT) {
            String key = instance + ":game:minecraft";
            if (PhoneProfiles.validAppKey(key)) return new PhoneGamepadTarget(window, key, "Minecraft", preset);
        } else {
            // Prefer the actual top-level's ID (e.g. steam_app_123), not a shared launcher's key.
            PhoneGamepadTarget app = application(window, instance, appId, false);
            if (app != null) return app;
            app = application(window, instance, launchKey, true);
            if (app != null) return app;
        }
        return new PhoneGamepadTarget(window, "", "", preset);
    }

    private static PhoneGamepadTarget application(int window, String instance, String raw, boolean launch) {
        if (raw == null || raw.isEmpty()) return null;
        String label = raw.trim();
        boolean desktop = label.regionMatches(true, label.length() - 8, ".desktop", 0, 8);
        if (desktop) label = label.substring(0, label.length() - 8).trim();
        String token = label.toLowerCase(Locale.ROOT);
        // Shared runtimes without a specific launcher cannot reliably distinguish two games.
        switch (token) {
            case "": case "linux": case "unknown": case "java": case "javaw": case "javaw.exe":
            case "sun-awt-x11-xframepeer": case "wine": case "wine64": case "wine-preloader":
            case "wine64-preloader": case "sdl_app": case "gamescope": return null;
        }
        // A desktop file and its matching app_id should survive either order of metadata arrival.
        String key = instance + (launch && !desktop ? ":key:" + label : ":id:" + token);
        return PhoneProfiles.validAppKey(key) ? new PhoneGamepadTarget(window, key, label, Profile.STANDARD) : null;
    }
}
