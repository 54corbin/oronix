package today.honkai.oronix.input;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.input.PhoneGamepadEditor.Profile;
import today.honkai.oronix.input.PhoneProfiles.Action;
import today.honkai.oronix.input.PhoneProfiles.Element;
import today.honkai.oronix.input.PhoneProfiles.Scheme;

public final class PhoneProfilesTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void migration() throws IOException {
        Map<String, String> legacy = Map.of(
            "ext_phone_layout_gamepad_wide", "OLD,120,80;A,110,90,0.25,0.5",
            "ext_phone_layout_gamepad_tall", "B,120,80;HOTBAR,110,90",
            "ext_phone_layout_minecraft_wide", "LB,120,80;HOTBAR,130,70",
            "ext_phone_layout_minecraft_tall", "RIGHT_STICK,110,90;A,140,60;broken");
        PhoneProfiles migrated = PhoneProfiles.migrate(legacy::get, "Pad", "方块");
        PhoneProfiles saved = PhoneProfiles.decode(migrated.encode());
        Scheme pad = saved.get(saved.defaultId(Profile.STANDARD));
        Scheme mc = saved.get(saved.defaultId(Profile.MINECRAFT));
        check(saved.schemes().size() == 5 && pad.name.equals("Pad 1") && mc.name.equals("方块 1"),
            "one personal default per migrated preset");
        check(pad.wide.encode().equals("A,110,90,0.25,0.5") && pad.tall.encode().equals("B,120,80"),
            "standard orientations and retired controls");
        check(mc.wide.encode().equals("HOTBAR,130,70") && mc.tall.encode().equals("A,140,60"),
            "Minecraft orientations and retired controls");
        check(!PhoneProfiles.migrate(k -> k.contains("minecraft") ? "LB,120,80" : null,
            "Pad", "MC").hasPersonal(), "retired overrides alone do not create a profile");

        PhoneProfiles one = saved.remove(pad);
        check(one.defaultId(Profile.STANDARD) == Profile.STANDARD.id && one.isDefault(mc),
            "removing a default affects only its preset");
        byte[] marker = one.remove(mc).encode();
        check(marker.length > 0, "empty catalogue must still mark migration complete");
        PhoneProfiles restored = PhoneProfiles.decode(marker);
        check(!restored.hasPersonal() && saved.isDefault(pad), "no resurrection or snapshot mutation");
        for (Profile p : Profile.values()) {
            Scheme builtin = restored.get(p.id);
            check(restored.isDefault(builtin) && builtin.wide.encode().isEmpty()
                && builtin.tall.encode().isEmpty(), "restored builtin " + p);
        }
    }

    private static void roundTrip() throws IOException {
        PhoneProfiles base = new PhoneProfiles();
        Scheme s = base.get(Profile.KEYBOARD.id).copy(base.freeId(), "键盘,:;|🎮");
        PhoneBinding chord = PhoneBinding.key(30, ModifierRailLogic.MOD_CTRL | ModifierRailLogic.MOD_SHIFT);
        s.actions.put("a1", new Action("a1", "动作;,:↑", chord));
        s.controls.put("A", new Element("A", "主", true, null, "a1"));
        s.controls.put("b2", new Element("b2", "副;|", false, null, "a1"));
        s.controls.put("b1", new Element("b1", "↓", false, PhoneBinding.wheel(1), null));
        s.wide.move("b2", 0.25f, 0.75f);
        s.tall.setOpacity("b1", 55);
        PhoneProfiles edited = base.change(s, true);
        byte[] bytes = edited.encode();
        PhoneProfiles loaded = PhoneProfiles.decode(bytes);
        Scheme copy = loaded.get(s.id);
        check(!base.hasPersonal() && loaded.isDefault(copy) && copy.name.equals(s.name), "personal default");
        check(copy.actions.get("a1").name.equals("动作;,:↑") && copy.controls.get("b2").label.equals("副;|"),
            "Unicode and delimiters");
        check(List.copyOf(copy.controls.keySet()).equals(List.copyOf(s.controls.keySet())), "stack order");
        for (String id : List.of("A", "b2")) {
            Element e = copy.controls.get(id);
            check("a1".equals(e.actionId) && e.hold == id.equals("A") && chord.equals(copy.resolve(e)),
                "shared chord and independent hold " + id);
        }
        check(PhoneBinding.wheel(1).equals(copy.controls.get("b1").direct), "direct custom wheel");
        check(Arrays.equals(bytes, loaded.encode()), "canonical re-encoding");
        Scheme draft = copy.copy(copy.id, copy.name);
        draft.wide.reset();
        draft.tall.reset();
        check(copy.wide.encode().equals("b2,100,100,0.25,0.75") && copy.tall.opacity("b1") == 55,
            "draft reset leaves saved layouts intact");
        PhoneProfiles reset = loaded.change(draft, false);
        check(reset.defaultId(Profile.KEYBOARD) == Profile.KEYBOARD.id && reset.hasPersonal(),
            "restore builtin without deleting personal profile");
    }

    // Write PAD v2 directly so malformed fixtures never pass through encoder validation.
    private static final class Record {
        int id = 1, preset = Profile.KEYBOARD.id;
        String name = "Keys", action = "k:30:0", control = "b1", code = "a1", layout = "";
        boolean primary, hold;
        int lookFlag;
        String secondAction = "a1";
        int actions = 1, controls = 1;

        void write(DataOutputStream out) throws IOException {
            out.writeInt(id);
            out.writeUTF(name);
            out.writeInt(preset);
            out.writeBoolean(primary);
            out.writeByte(lookFlag);
            out.writeInt(actions);
            for (int i = 0; i < actions; i++) {
                out.writeUTF(i == 0 ? "a1" : secondAction);
                out.writeUTF(i == 0 ? "Action" : "action");
                out.writeUTF(action);
            }
            out.writeInt(controls);
            for (int i = 0; i < controls; i++) {
                out.writeUTF(control);
                out.writeUTF("");
                out.writeBoolean(hold);
                out.writeUTF(code);
            }
            out.writeUTF(layout);
            out.writeUTF("");
        }
    }

    private static byte[] wire(Record... records) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(0x50414402);
        out.writeInt(records.length);
        for (Record record : records) record.write(out);
        return bytes.toByteArray();
    }

    private static void reject(String reason, byte[] bytes) {
        try {
            PhoneProfiles.decode(bytes);
            throw new AssertionError("Accepted " + reason);
        } catch (IOException expected) {
            // Invalid snapshots must fail as a whole, not return a partially loaded catalogue.
        }
    }

    private static void invalid(String reason, java.util.function.Consumer<Record> edit) throws IOException {
        Record record = new Record();
        edit.accept(record);
        reject(reason, wire(record));
    }

    private static void rejectRead(ByteArrayInputStream in, long size) {
        try {
            PhoneProfiles.readBytes(in, size);
            throw new AssertionError("accepted mismatched size " + size);
        } catch (IOException expected) {
            // Invalid length or file changed after the size check.
        }
    }

    private static void boundedRead() throws IOException {
        byte[] marker = new PhoneProfiles().encode();
        ByteArrayInputStream chunks = new ByteArrayInputStream(marker) {
            @Override public int read(byte[] dst, int off, int len) {
                check(dst.length == marker.length, "allocate only the reported size");
                return super.read(dst, off, Math.min(2, len));
            }
        };
        check(Arrays.equals(marker, PhoneProfiles.readBytes(chunks, marker.length)), "short reads");
        int max = PhoneProfiles.MAX_BYTES;
        for (long size : new long[] {-1, 0, marker.length - 1, max + 1, (1L << 32) + marker.length}) {
            ByteArrayInputStream in = new ByteArrayInputStream(marker);
            rejectRead(in, size);
            check(in.available() == marker.length, "reject before reading " + size);
        }
        rejectRead(new ByteArrayInputStream(marker), marker.length + 1);
        rejectRead(new ByteArrayInputStream(Arrays.copyOf(marker, marker.length + 1)), marker.length);
        byte[] data = new byte[max + 1];
        check(PhoneProfiles.readBytes(new ByteArrayInputStream(data, 0, max), max).length == max,
            "exact size limit");
        rejectRead(new ByteArrayInputStream(data), max);
    }

    private static void corruption() throws IOException {
        byte[] valid = wire(new Record());
        check(PhoneProfiles.decode(valid).get(1) != null, "fixture is valid before corruption");
        for (int n = 0; n < valid.length; n++) reject("prefix " + n, Arrays.copyOf(valid, n));
        reject("trailing byte", Arrays.copyOf(valid, valid.length + 1));
        reject("oversized file", Arrays.copyOf(valid, PhoneProfiles.MAX_BYTES + 1));
        Record[] many = new Record[33];
        for (int i = 0; i < many.length; i++) {
            many[i] = new Record();
            many[i].id = i + 1;
            many[i].name += i;
        }
        check(!PhoneProfiles.decode(wire(Arrays.copyOf(many, 32))).canAdd(), "full catalogue");
        reject("profile count", wire(many));
        byte[] header = wire();
        header[3] = 3;
        reject("unknown version", header);
        header[3] = 2;
        header[0] = 0;
        reject("bad magic", header);

        Record first = new Record(), second = new Record();
        second.name = "Other";
        reject("duplicate id", wire(first, second));
        second.id = 2;
        second.name = "KEYS";
        reject("case-insensitive duplicate name", wire(first, second));
        second.name = "Other";
        first.primary = second.primary = true;
        reject("two defaults", wire(first, second));
        invalid("duplicate action", r -> r.actions = 2);
        invalid("duplicate action name", r -> { r.actions = 2; r.secondAction = "a2"; });
        invalid("malformed boolean", r -> r.lookFlag = 2);
        invalid("duplicate button", r -> r.controls = 2);
        invalid("unsupported preset", r -> r.preset = -99);
        invalid("oversized name", r -> r.name = "x".repeat(33));
        invalid("control character", r -> r.name = "a\nb");
        invalid("negative count", r -> r.actions = -1);
        invalid("dangling action", r -> r.code = "a2");
        invalid("missing binding", r -> r.code = "");
        invalid("unsupported anchor", r -> r.control = "RIGHT_STICK");
        invalid("bound stick", r -> r.control = "LEFT_STICK");
        invalid("missing layout target", r -> r.layout = "b2,110,90");
        invalid("duplicate layout", r -> r.layout = "b1,110,90;b1,120,90");
        invalid("held wheel action", r -> { r.action = "w:1:0"; r.hold = true; });
        invalid("held direct wheel", r -> { r.code = "w:-1:0"; r.hold = true; });
        invalid("keyboard action on pad", r -> r.preset = Profile.STANDARD.id);
        String pad = PhoneBinding.options(true).get(0).encode();
        invalid("pad button on keyboard", r -> r.code = pad);
        invalid("unused pad action on keyboard", r -> { r.action = pad; r.code = "k:30:0"; });
        for (String bad : List.of("z:1:0", "k:999:0", "k:30:32", "w:1:1", "w:0:0", "k:030:0")) {
            invalid("illegal binding " + bad, r -> r.code = bad);
        }
    }

    public static void main(String[] args) throws IOException {
        migration();
        roundTrip();
        boundedRead();
        corruption();
    }
}
