package today.honkai.oronix.input;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/** Device-local phone layouts. All sessions share one queue, including initial migration. */
public final class PhoneProfileStore implements PhoneGamepadEditor.Store {
    private static final Executor IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_BYTES = 1 << 20;

    private final AtomicFile file;
    private final PhoneProfiles profiles;

    private PhoneProfileStore(AtomicFile file, PhoneProfiles profiles) {
        this.file = file;
        this.profiles = profiles;
    }

    public PhoneProfiles profiles() { return profiles; }
    public boolean writable() { return file != null; }

    public static void load(Context context, Consumer<PhoneProfileStore> done) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            PhoneProfileStore store = open(app);
            MAIN.post(() -> done.accept(store));
        });
    }

    private static PhoneProfileStore open(Context app) {
        try {
            File dir = app.getNoBackupFilesDir();
            if (dir == null) throw new IOException();
            File base = new File(dir, "phone-profiles");
            AtomicFile file = new AtomicFile(base);
            // Only migrate on confirmed absence. openRead restores legacy AtomicFile backups.
            if (Files.notExists(base.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(new File(dir, base.getName() + ".bak").toPath(), LinkOption.NOFOLLOW_LINKS)) {
                PhoneProfiles migrated = PhoneProfiles.migrate(key -> InputPrefs.legacyPhoneLayout(app, key),
                    I18n.t(S.pad_profile_standard), I18n.t(S.ext_minecraft));
                // Keep the recovered layouts writable even if the initial save fails.
                if (migrated.hasPersonal()) save(file, migrated);
                return new PhoneProfileStore(file, migrated);
            }
            return new PhoneProfileStore(file, PhoneProfiles.decode(read(file)));
        } catch (IOException | RuntimeException unreadable) {
            return new PhoneProfileStore(null, new PhoneProfiles());
        }
    }

    private static byte[] read(AtomicFile file) throws IOException {
        try (FileInputStream in = file.openRead()) {
            byte[] data = new byte[MAX_BYTES + 1];
            int used = 0;
            while (used < data.length) {
                int count = in.read(data, used, data.length - used);
                if (count < 0) return Arrays.copyOf(data, used);
                used += count;
            }
            throw new IOException("Oversized phone profiles");
        }
    }

    @Override public void write(PhoneProfiles snapshot, Consumer<Boolean> done) {
        IO.execute(() -> {
            boolean success = writable() && save(file, snapshot);
            MAIN.post(() -> done.accept(success));
        });
    }

    private static boolean save(AtomicFile file, PhoneProfiles snapshot) {
        try {
            byte[] bytes = snapshot.encode();
            if (bytes.length > MAX_BYTES) return false;
            FileOutputStream out = file.startWrite();
            try {
                out.write(bytes);
                out.getFD().sync();
                file.finishWrite(out);
            } catch (IOException | RuntimeException failure) {
                file.failWrite(out);
                return false;
            }
            // finishWrite can report a failed rename only to the system log.
            return Arrays.equals(bytes, read(file));
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }
}
