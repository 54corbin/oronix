package today.honkai.oronix.platform;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

public final class TerminalRecordingTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static class Mic implements TerminalRecording.Microphone {
        int starts, closes, samples;
        @Override public void start() { starts++; }
        @Override public int read(short[] buffer, int offset, int count) {
            int n = Math.min(517, count); // Short reads do not line up with second boundaries.
            for (int i = 0; i < n; i++) buffer[offset + i] = (short) (samples++ - 500);
            return n;
        }
        @Override public void close() { closes++; }
    }

    private static void send(File dir) throws IOException {
        TerminalRecording clip = new TerminalRecording();
        check(!clip.requestSend(), "No empty clip");
        Mic mic = new Mic() {
            @Override public int read(short[] buffer, int offset, int count) {
                if (samples > TerminalRecording.RATE) {
                    check(clip.requestSend(), "Stop during a read");
                    check(!clip.requestSend(), "Ignore repeated send");
                }
                return super.read(buffer, offset, count);
            }
        };
        List<Integer> seconds = new ArrayList<>();
        clip.capture(mic, seconds::add);
        check(seconds.equals(List.of(0, 1)), "Progress starts at first audio");
        check(mic.starts == 1 && mic.closes == 1, "Release before publishing");
        check(dir.list().length == 0, "No audio exposed during capture");
        File file = clip.publish(dir);
        try {
            check(file.getName().matches("recording-[a-f0-9-]+\\.wav"), "Shell-safe filename");
            check(Files.getPosixFilePermissions(file.toPath()).equals(
                PosixFilePermissions.fromString("rw-------")), "Private mode");
            byte[] raw = Files.readAllBytes(file.toPath());
            ByteBuffer wav = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            String header = new String(raw, 0, 44, StandardCharsets.US_ASCII);
            check(header.startsWith("RIFF") && header.startsWith("WAVEfmt ", 8)
                && header.startsWith("data", 36), "RIFF/WAVE chunks");
            check(wav.getInt(4) == raw.length - 8 && wav.getInt(16) == 16
                && wav.getInt(40) == mic.samples * 2 && raw.length == 44 + mic.samples * 2, "Exact sizes");
            check(wav.getShort(20) == 1 && wav.getShort(22) == 1 && wav.getInt(24) == 16000
                && wav.getInt(28) == 32000 && wav.getShort(32) == 2 && wav.getShort(34) == 16, "Mono PCM16");
            for (int i = 0; i < mic.samples; i++) {
                if (wav.getShort(44 + i * 2) != (short) (i - 500)) throw new AssertionError("Lost sample " + i);
            }
        } finally {
            Files.delete(file.toPath());
        }
    }

    private static void cancelAndFail(File dir) throws IOException {
        TerminalRecording stale = new TerminalRecording();
        Mic unopened = new Mic();
        stale.cancel();
        stale.capture(unopened, n -> { throw new AssertionError("Stale start"); });
        check(unopened.starts == 0 && unopened.closes == 1, "Cancel before worker starts");
        TerminalRecording cancelled = new TerminalRecording();
        Mic mic = new Mic();
        cancelled.capture(mic, n -> cancelled.cancel());
        check(mic.closes == 1 && !cancelled.requestSend() && cancelled.publish(dir) == null, "Cancel mid-clip");

        TerminalRecording failed = new TerminalRecording();
        Mic broken = new Mic() {
            @Override public int read(short[] buffer, int offset, int count) {
                if (samples == 0) return super.read(buffer, offset, count);
                check(failed.requestSend(), "Send queued before failure");
                return -1;
            }
        };
        try {
            failed.capture(broken, n -> {});
            throw new AssertionError("Expected read failure");
        } catch (IOException expected) {
            check(broken.closes == 1 && failed.publish(dir) == null, "Never publish broken capture");
        }
    }

    private static void limitAndTeardown(File dir) throws IOException {
        TerminalRecording clip = new TerminalRecording();
        Mic mic = new Mic();
        clip.capture(mic, n -> {});
        check(mic.samples == 300 * 16000 && mic.closes == 1, "Stop and release at five minutes");
        check(clip.publish(dir) == null && clip.requestSend(), "Limit waits for explicit Send");
        Path runtime = dir.toPath().resolve("runtime");
        for (boolean symlink : new boolean[]{false, true}) {
            if (symlink) Files.createSymbolicLink(runtime, dir.toPath());
            try {
                clip.publish(runtime.toFile());
                throw new AssertionError("Wrote to missing or symlinked directory");
            } catch (IOException expected) {
                check(Files.exists(runtime) == symlink, "Never recreate a stopped runtime");
            } finally {
                Files.deleteIfExists(runtime);
            }
        }
        clip.cancel();
        check(clip.publish(dir) == null && dir.list().length == 0, "Leaving before queued write discards clip");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("terminal-recording-test-");
        try {
            send(dir.toFile());
            cancelAndFail(dir.toFile());
            limitAndTeardown(dir.toFile());
        } finally {
            Files.delete(dir);
        }
        System.out.println("TerminalRecordingTest: " + checks + " checks passed");
    }
}
