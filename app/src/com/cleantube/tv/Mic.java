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
    private static final long SILENT_MS = 10 * 1000L;   // YouTube gives up before this
    private static final long LONGEST_MS = 60 * 1000L;  // YouTube stops long before this

    private final AudioManager audio;
    private final Listener listener;
    private final Object inUse = new Object();   // before Android 10 only one recorder can be open
    private volatile int opened;    // id of the last recording that got an open microphone
    private volatile int current;   // id of the recording that runs, 0 for none

    Mic(Context context, Listener listener) {
        audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        this.listener = listener;
    }

    synchronized void start(final int id) {
        opened = 0;
        current = id;
        new Thread(() -> {
            synchronized (inUse) {   // the recording before this one closes within 50 ms
                record(id);
            }
        }, "mic").start();
    }

    /** Returns the id of the recording this stopped, 0 for none. */
    synchronized int stop() {
        int id = current;
        current = 0;
        return id;
    }

    /** Stops this recording, and leaves a newer one alone. Returns false when it had stopped. */
    synchronized boolean stop(int id) {
        if (current != id) return false;
        current = 0;
        return true;
    }

    /** For a TV that never answers when a microphone is opened or closed: gives up on it. */
    void giveUpUnlessOpen(int id) {
        if (opened != id && stop(id)) listener.failed(id);
    }

    private void record(int id) {
        boolean worked = record(id, MediaRecorder.AudioSource.VOICE_RECOGNITION, true)
                || record(id, MediaRecorder.AudioSource.MIC, false);
        if (!worked && stop(id)) listener.failed(id);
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
            opened = id;
            if (current == id) listener.started(id);
            short[] in = new short[CHUNK];
            byte[] out = new byte[CHUNK * 2];
            long start = SystemClock.elapsedRealtime();
            boolean clicked = true;
            int live = 0;            // pieces with sound in a row
            boolean ready = false;   // the remote is connected
            while (current == id) {
                int n = read(r, in, id);
                if (n <= 0) return n == 0;
                // Sound that starts or ends within a piece makes a click, so drop the next one too.
                boolean clicks = clicks(in, n);
                if (clicks || clicked || isFlat(in, n)) {
                    Arrays.fill(in, 0, n, (short) 0);
                    live = 0;
                } else if (++live == 3 && !ready) {
                    ready = true;
                    if (current == id) listener.ready(id);
                }
                clicked = clicks;
                long ran = SystemClock.elapsedRealtime() - start;
                if (leaveWhenFlat && !ready && ran > FLAT_MS) {
                    if (pluggedIn()) return false;
                    leaveWhenFlat = false;
                }
                if (ran > LONGEST_MS) {
                    if (stop(id)) listener.failed(id);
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
     * Reads one piece. Returns 0 when the recording was stopped and -1 when the input gives
     * nothing. A normal read would wait for ever and block the next recording. A remote may
     * only be slow, so without another microphone to try this waits longer.
     */
    private int read(AudioRecord r, short[] in, int id) {
        int got = 0;
        long last = SystemClock.elapsedRealtime();
        while (got < CHUNK) {
            if (current != id) return 0;
            int n = r.read(in, got, CHUNK - got, AudioRecord.READ_NON_BLOCKING);
            if (n < 0) return -1;
            got += n;
            if (n > 0) last = SystemClock.elapsedRealtime();
            else if (SystemClock.elapsedRealtime() - last > (pluggedIn() ? FLAT_MS : SILENT_MS)) return -1;
            else SystemClock.sleep(10);
        }
        return got;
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
    static boolean clicks(short[] s, int n) {
        int run = 1;
        for (int i = 1; i < n; i++) {
            run = s[i] == s[i - 1] ? run + 1 : 1;
            if (run >= BLOCK && Math.abs(s[i]) > LOUD) return true;
        }
        return false;
    }

    /** One value from start to end, such as the zeros some microphones send in silence. */
    static boolean isFlat(short[] s, int n) {
        for (int i = 1; i < n; i++) if (s[i] != s[0]) return false;
        return true;
    }
}
