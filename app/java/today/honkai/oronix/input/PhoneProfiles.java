package today.honkai.oronix.input;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;
import today.honkai.oronix.input.PhoneGamepadEditor.Profile;
import today.honkai.oronix.input.PhoneGamepadLogic.Control;

/** Built-ins are regenerated, never overwritten. Published catalogues are copy-on-write snapshots. */
public final class PhoneProfiles {
    private static final int FORMAT_V2 = 0x50414402, FORMAT_V3 = 0x50414403;
    private static final int MAX_BINDINGS = 256;
    static final int MAX_BYTES = 1 << 20;
    private static final int MAX_PROFILES = 32;
    static final int MAX_CONTROLS = 128, MAX_ACTIONS = 128;
    public static final int STANDARD = -1, MINECRAFT = -2, KEYBOARD = -3;

    public static final class Action {
        public final String id, name;
        public final PhoneBinding binding;

        Action(String id, String name, PhoneBinding binding) {
            this.id = id;
            this.name = name;
            this.binding = binding;
        }
    }

    /** Null anchor for free buttons. An anchored button can be remapped like any other button. */
    static final class Element {
        final String id, label, actionId;
        final Control anchor;
        final PhoneBinding direct;
        final boolean hold;

        Element(String id, String label, boolean hold, PhoneBinding direct, String actionId) {
            this.id = id;
            anchor = numbered(id, 'b') ? null : Control.valueOf(id);
            this.label = label;
            this.hold = hold;
            this.direct = direct;
            this.actionId = actionId;
        }
    }

    public static final class Scheme {
        public final int id;
        public final String name;
        public final Profile preset;
        final Map<String, Element> controls = new LinkedHashMap<>(); // back to front
        final Map<String, Action> actions = new LinkedHashMap<>();
        PhoneGamepadLayout wide = new PhoneGamepadLayout(), tall = new PhoneGamepadLayout();
        boolean look;

        Scheme(int id, String name, Profile preset) {
            this.id = id;
            this.name = name;
            this.preset = preset;
            look = minecraft();
        }

        public boolean gamepad() { return preset == Profile.STANDARD; }
        public boolean minecraft() { return preset == Profile.MINECRAFT; }
        public Collection<Action> actions() { return Collections.unmodifiableCollection(actions.values()); }

        Scheme copy(int id, String name) {
            Scheme s = new Scheme(id, name, preset);
            s.look = look;
            s.actions.putAll(actions);
            s.controls.putAll(controls);
            s.wide = wide.copy();
            s.tall = tall.copy();
            return s;
        }

        PhoneBinding resolve(Element e) { return e.actionId == null ? e.direct : actions.get(e.actionId).binding; }

        void addAnchor(Control c) {
            PhoneBinding binding = gamepad() ? (c.key < 0 ? null : PhoneBinding.pad(c.key))
                : MinecraftGamepadLogic.binding(c);
            boolean hold = binding != null && (gamepad() || (c != Control.START && c != Control.CONFIRM
                && c != Control.X && c != Control.Y));
            controls.put(c.name(), new Element(c.name(), "", hold, binding, null));
        }

        private void validate() {
            require(id > 0 && validName(name, 32));
            require(!gamepad() || !look);
            require(!minecraft() || look);
            require(actions.size() <= MAX_ACTIONS && controls.size() <= MAX_CONTROLS);
            TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (Action a : actions.values()) {
                require(numbered(a.id, 'a') && validName(a.name, 20) && a.binding.gamepad() == gamepad());
                require(names.add(a.name));
            }
            for (Element e : controls.values()) {
                Control c = e.anchor;
                require(c == null || supported(c, gamepad(), minecraft(), look));
                boolean button = c == null || c.key >= 0 || c == Control.CONFIRM;
                require(e.label.isEmpty() || validName(e.label, 20));
                if (button) {
                    require((e.direct == null) != (e.actionId == null));
                    require(e.actionId == null || actions.containsKey(e.actionId));
                    PhoneBinding b = resolve(e);
                    require(b.gamepad() == gamepad() && (!e.hold || b.allowsHold()));
                } else require(e.direct == null && e.actionId == null && !e.hold && e.label.isEmpty());
            }
        }
    }

    static boolean supported(Control c, boolean gamepad, boolean minecraft, boolean look) {
        if (gamepad) return !c.isMinecraftOnly();
        switch (c) {
            case RIGHT_STICK: case LB: case RB: return false;
            case LOOK_MODE: case LOOK_SPEED: return look;
            case HOTBAR: case CONFIRM: return minecraft;
            default: return true;
        }
    }

    private static Scheme builtin(Profile preset) {
        Scheme s = new Scheme(preset.id, "", preset);
        if (preset == Profile.KEYBOARD) {
            for (Control c : new Control[]{Control.LEFT_STICK, Control.A, Control.LT, Control.RT, Control.Y,
                    Control.START}) s.addAnchor(c);
        } else {
            for (Control c : Control.values()) {
                if (supported(c, s.gamepad(), s.minecraft(), s.look)) s.addAnchor(c);
            }
        }
        return s;
    }

    private final Map<Integer, Scheme> schemes = new LinkedHashMap<>();
    private final Map<String, Integer> bindings = new LinkedHashMap<>();
    private final EnumMap<Profile, Integer> defaults = new EnumMap<>(Profile.class);

    public PhoneProfiles() {
        for (Profile preset : Profile.values()) {
            schemes.put(preset.id, builtin(preset));
            defaults.put(preset, preset.id);
        }
    }

    private PhoneProfiles(PhoneProfiles src) {
        schemes.putAll(src.schemes);
        defaults.putAll(src.defaults);
        bindings.putAll(src.bindings);
    }

    static boolean validAppKey(String key) {
        if (key == null || key.length() > 128 + 6 + 256) return false;
        String[] parts = key.split(":", 3);
        if (parts.length != 3 || !parts[0].matches("[A-Za-z0-9._-]{1,128}")) return false;
        String kind = parts[1], token = parts[2];
        if (!kind.equals("id") && !kind.equals("key") && !kind.equals("game")) return false;
        return validName(token, 256) && token.indexOf('/') < 0 && token.indexOf('\\') < 0;
    }

    int boundId(String key) { return bindings.getOrDefault(key, 0); }

    boolean canBind(String key) {
        return validAppKey(key) && (bindings.size() < MAX_BINDINGS || bindings.containsKey(key));
    }

    PhoneProfiles bind(String key, int id) {
        require(id == 0 ? validAppKey(key) : canBind(key) && schemes.containsKey(id));
        if (boundId(key) == id) return this;
        PhoneProfiles next = new PhoneProfiles(this);
        if (id == 0) next.bindings.remove(key);
        else next.bindings.put(key, id);
        return next;
    }

    int bindingCount(int id) {
        return Collections.frequency(bindings.values(), id);
    }

    public Collection<Scheme> schemes() { return Collections.unmodifiableCollection(schemes.values()); }
    public Scheme get(int id) { return schemes.get(id); }
    public int defaultId(Profile preset) { return defaults.get(preset); }
    public boolean isDefault(Scheme s) { return defaultId(s.preset) == s.id; }
    public boolean hasPersonal() { return schemes.size() > defaults.size(); }
    public boolean canAdd() { return schemes.size() - defaults.size() < MAX_PROFILES; }

    int freeId() {
        int id = 1;
        while (schemes.containsKey(id)) id++;
        return id;
    }

    boolean available(int id, String name) {
        if (!validName(name, 32)) return false;
        for (Scheme other : schemes.values()) {
            if (other.id != id && other.name.equalsIgnoreCase(name)) return false;
        }
        return true;
    }

    PhoneProfiles change(Scheme personal, boolean asDefault) {
        PhoneProfiles next = new PhoneProfiles(this);
        if (personal.id > 0) next.schemes.put(personal.id, personal);
        if (asDefault) next.defaults.put(personal.preset, personal.id);
        else if (isDefault(personal)) next.defaults.put(personal.preset, personal.preset.id);
        return next;
    }

    PhoneProfiles remove(Scheme s) {
        require(s.id > 0);
        PhoneProfiles next = change(s, false);
        next.schemes.remove(s.id);
        next.bindings.values().removeIf(id -> id == s.id);
        return next;
    }

    public static PhoneProfiles migrate(Function<String, String> read, String standard, String minecraft) {
        PhoneProfiles result = new PhoneProfiles();
        for (Profile preset : new Profile[]{Profile.STANDARD, Profile.MINECRAFT}) {
            boolean mc = preset == Profile.MINECRAFT;
            String prefix = "ext_phone_layout_" + (mc ? "minecraft_" : "gamepad_");
            Scheme s = result.get(preset.id).copy(result.freeId(), (mc ? minecraft : standard) + " 1");
            s.wide = PhoneGamepadLayout.parse(read.apply(prefix + "wide"));
            s.tall = PhoneGamepadLayout.parse(read.apply(prefix + "tall"));
            s.wide.retain(s.controls.keySet());
            s.tall.retain(s.controls.keySet());
            if (!s.wide.encode().isEmpty() || !s.tall.encode().isEmpty()) result = result.change(s, true);
        }
        return result;
    }

    static boolean validName(String name, int limit) {
        if (name == null || name.isEmpty() || name.length() > limit || !name.equals(name.trim())) return false;
        for (int i = 0; i < name.length(); i++) if (Character.isISOControl(name.charAt(i))) return false;
        return true;
    }

    private static boolean numbered(String id, char prefix) {
        if (id.length() < 2 || id.length() > 9 || id.charAt(0) != prefix || id.charAt(1) == '0') return false;
        for (int i = 1; i < id.length(); i++) if (id.charAt(i) < '0' || id.charAt(i) > '9') return false;
        return true;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid phone profile");
    }

    /** Bounded, flat records with stable tags and explicit IDs, not enum ordinals or Java serialization. */
    public byte[] encode() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(bindings.isEmpty() ? FORMAT_V2 : FORMAT_V3);
        require(schemes.size() - defaults.size() <= MAX_PROFILES);
        out.writeInt(schemes.size() - defaults.size());
        for (Scheme s : schemes.values()) {
            if (s.id < 0) continue;
            s.validate();
            out.writeInt(s.id);
            out.writeUTF(s.name);
            out.writeInt(s.preset.id);
            out.writeBoolean(isDefault(s));
            out.writeBoolean(s.look);
            out.writeInt(s.actions.size());
            for (Action a : s.actions.values()) {
                out.writeUTF(a.id);
                out.writeUTF(a.name);
                out.writeUTF(a.binding.encode());
            }
            out.writeInt(s.controls.size());
            for (Element e : s.controls.values()) {
                out.writeUTF(e.id);
                out.writeUTF(e.label);
                out.writeBoolean(e.hold);
                out.writeUTF(e.actionId != null ? e.actionId : e.direct == null ? "" : e.direct.encode());
            }
            out.writeUTF(s.wide.encode());
            out.writeUTF(s.tall.encode());
        }
        if (!bindings.isEmpty()) {
            out.writeInt(bindings.size());
            for (Map.Entry<String, Integer> entry : bindings.entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeInt(entry.getValue());
            }
        }
        if (bytes.size() > MAX_BYTES) throw new IOException("Too many phone settings");
        return bytes.toByteArray();
    }

    private static int count(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        require(n >= 0 && n <= max);
        return n;
    }

    private static boolean flag(DataInputStream in) throws IOException {
        int value = in.readUnsignedByte();
        require(value <= 1);
        return value == 1;
    }

    static byte[] readBytes(InputStream in, long size) throws IOException {
        // Even an empty catalogue contains the format and profile count.
        if (size < 2 * Integer.BYTES || size > MAX_BYTES) throw new IOException("Invalid phone settings size");
        byte[] bytes = new byte[(int) size];
        new DataInputStream(in).readFully(bytes);
        if (in.read() != -1) throw new IOException("Phone settings grew during read");
        return bytes;
    }

    public static PhoneProfiles decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("Oversized phone settings");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int format = in.readInt();
        if (format != FORMAT_V2 && format != FORMAT_V3) throw new IOException("Unknown phone settings version");
        PhoneProfiles result = new PhoneProfiles();
        try {
            for (int n = count(in, MAX_PROFILES); n > 0; n--) {
                int id = in.readInt();
                String name = in.readUTF();
                Scheme base = result.get(in.readInt());
                require(base != null && base.id < 0 && result.get(id) == null && result.available(id, name));
                Scheme s = new Scheme(id, name, base.preset);
                boolean asDefault = flag(in);
                require(!asDefault || result.isDefault(base));
                s.look = flag(in);
                for (int a = count(in, MAX_ACTIONS); a > 0; a--) {
                    Action action = new Action(in.readUTF(), in.readUTF(), PhoneBinding.parse(in.readUTF()));
                    require(s.actions.put(action.id, action) == null);
                }
                for (int b = count(in, MAX_CONTROLS); b > 0; b--) {
                    String key = in.readUTF(), label = in.readUTF();
                    boolean hold = flag(in);
                    String code = in.readUTF();
                    String link = numbered(code, 'a') ? code : null;
                    PhoneBinding binding = code.isEmpty() || link != null ? null : PhoneBinding.parse(code);
                    require(s.controls.put(key, new Element(key, label, hold, binding, link)) == null);
                }
                s.validate();
                s.wide = PhoneGamepadLayout.parse(in.readUTF(), s.controls.keySet());
                s.tall = PhoneGamepadLayout.parse(in.readUTF(), s.controls.keySet());
                result.schemes.put(id, s);
                if (asDefault) result.defaults.put(s.preset, id);
            }
            if (format == FORMAT_V3) {
                for (int n = count(in, MAX_BINDINGS); n > 0; n--) {
                    String key = in.readUTF();
                    int id = in.readInt();
                    require(validAppKey(key) && result.get(id) != null && !result.bindings.containsKey(key));
                    result.bindings.put(key, id);
                }
            }
            require(in.read() == -1);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Malformed phone settings", invalid);
        }
        return result;
    }
}
