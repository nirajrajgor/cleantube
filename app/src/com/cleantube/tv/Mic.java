package com.cleantube.tv;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Base64;

import java.util.Arrays;

/**
 * Records for YouTube's voice search. The web view can only record from Android's plain
 * microphone input, and many TVs have none: on a Hisense TV that input gives one fixed
 * value for ever. The microphone in the remote is only connected for apps that record for
 * voice recognition, so we do that here and hand the sound to the page.
 */
final class Mic {

    interface Listener {
        /** The microphone is open. Called on the recording thread, again after a change of input. */
        void started(int id);

        /** Sound comes in, so the user can speak. Called on the recording thread. */
        void ready(int id);

        /** Called on the recording thread with 16-bit mono sound at RATE, as base64. */
        void sound(int id, String pcm);

        /** The microphone could not be opened, or stopped working. */
        void failed(int id);
    }

    static final int RATE = 16000;   // every Android device can record speech at this rate
    private static final int CHUNK = RATE / 20;         // 50 ms
    private static final int BLOCK = RATE / 200;        // 5 ms
    private static final int LOUD = 1000;               // quieter repeats don't click
    private static final long FLAT_MS = 3000;           // the remote can need a second to start
    private static final long LONGEST_MS = 60 * 1000L;  // YouTube stops long before this

    private final AudioManager audio;
    private final Listener listener;
    private final Object inUse = new Object();   // before Android 10 only one recorder can be open
    private volatile int current;   // id of the recording that runs, 0 for none

    Mic(Context context, Listener listener) {
        audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        this.listener = listener;
    }

    void start(final int id) {
        current = id;
        new Thread(() -> {
            synchronized (inUse) {   // the recording before this one closes within 50 ms
                record(id);
            }
        }, "mic").start();
    }

    void stop() {
        current = 0;
    }

    /** Stops this recording, and leaves a newer one alone. UI thread only, like start(). */
    void stop(int id) {
        if (current == id) current = 0;
    }

    private void record(int id) {
        boolean worked = record(id, MediaRecorder.AudioSource.VOICE_RECOGNITION, true)
                || record(id, MediaRecorder.AudioSource.MIC, false);
        if (!worked && current == id) {
            current = 0;
            listener.failed(id);
        }
    }

    /** Records until stopped. Returns false when this input does not work, to try the next. */
    private boolean record(int id, int source, boolean leaveWhenFlat) {
        if (current != id) return true;
        AudioRecord r = null;
        try {
            int size = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            r = new AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(size, RATE));   // half a second
            if (r.getState() != AudioRecord.STATE_INITIALIZED) return false;
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return false;
            if (current == id) listener.started(id);
            short[] in = new short[CHUNK];
            byte[] out = new byte[CHUNK * 2];
            long start = SystemClock.elapsedRealtime();
            boolean wasDead = true;
            int live = 0;            // pieces with sound in a row
            boolean ready = false;   // the remote is connected
            while (current == id) {
                int n = r.read(in, 0, CHUNK);
                if (n <= 0) return false;
                // Sound that starts or ends within a piece makes a click, so drop the next one too.
                boolean dead = isDead(in, n);
                if (dead || wasDead) {
                    Arrays.fill(in, 0, n, (short) 0);
                    live = 0;
                } else if (++live == 3 && !ready) {
                    ready = true;
                    if (current == id) listener.ready(id);
                }
                wasDead = dead;
                long ran = SystemClock.elapsedRealtime() - start;
                if (leaveWhenFlat && !ready && ran > FLAT_MS) {
                    if (pluggedIn()) return false;
                    leaveWhenFlat = false;
                }
                if (ran > LONGEST_MS) {
                    current = 0;
                    listener.failed(id);
                    return true;
                }
                for (int i = 0; i < n; i++) {
                    out[2 * i] = (byte) in[i];
                    out[2 * i + 1] = (byte) (in[i] >> 8);
                }
                if (current == id) listener.sound(id, Base64.encodeToString(out, 0, 2 * n, Base64.NO_WRAP));
            }
            return true;
        } catch (RuntimeException e) {   // no such input, or no permission any more
            return false;
        } finally {
            if (r != null) r.release();
        }
    }

    /**
     * Whether a microphone is plugged into the TV. Without one, a flat voice input is still
     * the best there is: the remote may only be slow, and leaving would disconnect it.
     */
    private boolean pluggedIn() {
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int type = d.getType();
            if (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET
                    || type == AudioDeviceInfo.TYPE_USB_ACCESSORY
                    || type == AudioDeviceInfo.TYPE_WIRED_HEADSET) return true;
        }
        return false;
    }

    /**
     * An input with no microphone behind it repeats one value. While a remote connects, that
     * value comes and goes, and each change is a loud click. 5 ms of it marks the whole piece.
     */
    static boolean isDead(short[] s, int n) {
        int run = 1, longest = 1;
        for (int i = 1; i < n; i++) {
            run = s[i] == s[i - 1] ? run + 1 : 1;
            if (run > longest) longest = run;
            if (run >= BLOCK && Math.abs(s[i]) > LOUD) return true;
        }
        return longest == n;   // quiet repeats, such as zeros between words, are fine
    }
}
