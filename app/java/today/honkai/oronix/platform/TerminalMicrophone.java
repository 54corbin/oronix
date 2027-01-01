package today.honkai.oronix.platform;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;

/** One foreground clip, owned exclusively by the terminal capture worker. */
final class TerminalMicrophone implements TerminalRecording.Microphone {
    private AudioRecord recorder;

    @Override public void start() {
        recorder = new AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(new AudioFormat.Builder()
                .setSampleRate(TerminalRecording.RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build())
            .build();
        recorder.startRecording();
        if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("Microphone did not start");
        }
    }

    @Override public int read(short[] samples, int offset, int count) {
        int n = recorder.read(samples, offset, count, AudioRecord.READ_BLOCKING);
        // TerminalRecording starts a fresh one-second block at offset zero.
        if (n > 0 && offset == 0) {
            AudioRecordingConfiguration config = recorder.getActiveRecordingConfiguration();
            if (config != null && config.isClientSilenced()) {
                throw new IllegalStateException("Microphone silenced");
            }
        }
        return n;
    }

    @Override public void close() {
        if (recorder == null) return;
        try {
            if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
        } finally {
            recorder.release();
            recorder = null;
        }
    }
}
