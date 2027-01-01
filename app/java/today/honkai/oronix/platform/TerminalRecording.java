package today.honkai.oronix.platform;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.function.IntConsumer;

/** One foreground clip. Capture and file creation run on the same serial worker. */
final class TerminalRecording {
    static final int RATE = 16000;
    static final int MAX_SECONDS = 300;

    interface Microphone extends AutoCloseable {
        void start();
        int read(short[] samples, int offset, int count);
        @Override void close();
    }

    private enum State { STARTING, RECORDING, READY, SENDING, CANCELLED }
    private volatile State state = State.STARTING;
    // Keep unsent samples out of the guest and backups. Grow by one second at a time, at most 9.6 MB.
    private final List<short[]> blocks = new ArrayList<>();
    private int samples;

    synchronized boolean requestSend() {
        if (state != State.RECORDING && state != State.READY) return false;
        state = State.SENDING;
        return true;
    }

    synchronized void cancel() { state = State.CANCELLED; }

    boolean sending() { return state == State.SENDING; }

    void capture(Microphone mic, IntConsumer progress) throws IOException {
        try (mic) {
            if (state != State.STARTING) return;
            mic.start();
            int reported = -1;
            while (state == State.STARTING || state == State.RECORDING) {
                int offset = samples % RATE;
                if (offset == 0) blocks.add(new short[RATE]);
                // Short blocking reads let the same worker release the mic on cancel or send.
                int count = Math.min(RATE / 25, RATE - offset);
                int n = mic.read(blocks.get(blocks.size() - 1), offset, count);
                if (n <= 0 || n > count) throw new IOException("Microphone read failed");
                samples += n;
                int seconds = samples / RATE;
                if (seconds == reported) continue;
                synchronized (this) {
                    if (state == State.CANCELLED || state == State.SENDING) break;
                    state = seconds == MAX_SECONDS ? State.READY : State.RECORDING;
                }
                reported = seconds;
                progress.accept(seconds);
            }
        } catch (IOException | RuntimeException e) {
            cancel(); // A queued Send must not publish a partial clip after a capture failure.
            throw e;
        }
    }

    /** Do not create a missing runtime tree or follow a replacement symlink during teardown. */
    File publish(File directory) throws IOException {
        if (!sending()) return null;
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing terminal runtime directory");
        }
        File file = new File(directory, "recording-" + UUID.randomUUID() + ".wav");
        var channel = Files.newByteChannel(file.toPath(),
            EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try (OutputStream out = Channels.newOutputStream(channel)) {
            writeWav(out);
        } catch (IOException | RuntimeException e) {
            file.delete();
            throw e;
        }
        if (sending()) return file;
        file.delete();
        return null;
    }

    private void writeWav(OutputStream out) throws IOException {
        int bytes = samples * Short.BYTES;
        ByteBuffer buffer = ByteBuffer.allocate(RATE * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes)
            .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
            .putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * Short.BYTES)
            .putShort((short) Short.BYTES).putShort((short) 16)
            .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        out.write(buffer.array(), 0, buffer.position());
        buffer.clear();
        int remaining = samples;
        for (short[] block : blocks) {
            int count = Math.min(block.length, remaining);
            buffer.asShortBuffer().put(block, 0, count);
            out.write(buffer.array(), 0, count * Short.BYTES);
            remaining -= count;
        }
    }
}
