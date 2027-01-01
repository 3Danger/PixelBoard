package com.akshaykadam.pixelboard.extension.gigaam.streaming;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android {@link AudioRecord} and {@link AudioManager} implementation of
 * {@link GigaAmAudioCapturePort} with refcounted {@code read}/{@code stop}/{@code release} safety.
 */
public final class AndroidGigaAmAudioCapture implements GigaAmAudioCapturePort {
    private static final String TAG = "GigaAmAudio";
    private static final int[] AUDIO_SOURCES = {
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
    };
    private static final FocusHandle NO_OP_FOCUS_HANDLE = new FocusHandle() {
        @Override
        public void close() {
            // No audio focus was granted.
        }
    };
    private static final AudioManager.OnAudioFocusChangeListener NO_OP_FOCUS_LISTENER =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    // Transient dictation handles explicit stop/cancel via IME lifecycle.
                }
            };

    private final Context appContext;

    public AndroidGigaAmAudioCapture(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        Context application = context.getApplicationContext();
        this.appContext = application != null ? application : context;
    }

    @Override
    public FocusHandle requestExclusiveFocus() {
        try {
            Object rawService = appContext.getSystemService(Context.AUDIO_SERVICE);
            if (!(rawService instanceof AudioManager)) {
                return NO_OP_FOCUS_HANDLE;
            }
            final AudioManager audioManager = (AudioManager) rawService;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attributes = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                final AudioFocusRequest request = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attributes)
                        .setAcceptsDelayedFocusGain(false)
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener(NO_OP_FOCUS_LISTENER)
                        .build();
                int result = audioManager.requestAudioFocus(request);
                if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                    Log.w(TAG, "Audio focus not granted, code=" + result);
                    return NO_OP_FOCUS_HANDLE;
                }
                final AtomicBoolean released = new AtomicBoolean(false);
                return new FocusHandle() {
                    @Override
                    public void close() {
                        if (released.compareAndSet(false, true)) {
                            try {
                                audioManager.abandonAudioFocusRequest(request);
                            } catch (RuntimeException e) {
                                Log.w(TAG, "Failed to abandon audio focus request", e);
                            }
                        }
                    }
                };
            }
            return requestLegacyFocus(audioManager);
        } catch (RuntimeException e) {
            Log.w(TAG, "Audio focus request failed", e);
            return NO_OP_FOCUS_HANDLE;
        }
    }

    @SuppressWarnings("deprecation")
    private static FocusHandle requestLegacyFocus(final AudioManager audioManager) {
        int result = audioManager.requestAudioFocus(
                NO_OP_FOCUS_LISTENER,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE);
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "Legacy audio focus not granted, code=" + result);
            return NO_OP_FOCUS_HANDLE;
        }
        final AtomicBoolean released = new AtomicBoolean(false);
        return new FocusHandle() {
            @Override
            public void close() {
                if (released.compareAndSet(false, true)) {
                    try {
                        audioManager.abandonAudioFocus(NO_OP_FOCUS_LISTENER);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Failed to abandon legacy audio focus", e);
                    }
                }
            }
        };
    }

    @Override
    public Session openSession(int sampleRate) throws CaptureException {
        if (sampleRate <= 0) {
            throw new CaptureException(
                    CaptureException.Reason.INIT_FAILED,
                    "Sample rate must be positive: " + sampleRate);
        }
        if (!hasRecordAudioPermission()) {
            throw new CaptureException(
                    CaptureException.Reason.PERMISSION_DENIED,
                    "RECORD_AUDIO permission not granted");
        }
        int minBufferBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferBytes <= 0) {
            throw new CaptureException(
                    CaptureException.Reason.INIT_FAILED,
                    "Unsupported AudioRecord buffer size: " + minBufferBytes);
        }
        int rawBufferBytes = Math.max(minBufferBytes * 2, sampleRate);
        int bufferSizeBytes = (rawBufferBytes + 1) & ~1;

        CaptureException.Reason failureReason = CaptureException.Reason.INIT_FAILED;
        Throwable lastError = null;

        for (int source : AUDIO_SOURCES) {
            AudioRecord record = null;
            try {
                record = new AudioRecord(
                        source,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSizeBytes);
                if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioRecord not initialized for source=" + source);
                    releaseQuietly(record);
                    continue;
                }
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "AudioRecord did not start recording for source=" + source);
                    failureReason = CaptureException.Reason.DEVICE_BUSY;
                    releaseQuietly(record);
                    continue;
                }
                return new AndroidAudioSession(record, sampleRate);
            } catch (SecurityException e) {
                releaseQuietly(record);
                throw new CaptureException(
                        CaptureException.Reason.PERMISSION_DENIED,
                        "RECORD_AUDIO rejected by system",
                        e);
            } catch (IllegalStateException e) {
                Log.w(TAG, "AudioRecord startRecording failed for source=" + source);
                failureReason = CaptureException.Reason.DEVICE_BUSY;
                lastError = e;
                releaseQuietly(record);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "AudioRecord rejected config for source=" + source);
                lastError = e;
                releaseQuietly(record);
            }
        }

        throw new CaptureException(
                failureReason,
                "Unable to open AudioRecord for any configured source",
                lastError);
    }

    private boolean hasRecordAudioPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void releaseQuietly(AudioRecord record) {
        if (record == null) {
            return;
        }
        try {
            if (record.getState() == AudioRecord.STATE_INITIALIZED
                    && record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop();
            }
        } catch (IllegalStateException ignored) {
            // Best-effort stop before release.
        }
        try {
            record.release();
        } catch (RuntimeException ignored) {
            // Best-effort native release.
        }
    }

    /**
     * Refcounted session wrapper guaranteeing {@link AudioRecord#release()} never races
     * an in-flight {@link AudioRecord#read(short[], int, int)} or {@link AudioRecord#stop()}.
     */
    private static final class AndroidAudioSession implements Session {
        private static final long RELEASE_WAIT_TIMEOUT_MS = 2_000L;

        private final AudioRecord record;
        private final int maxReadShorts;
        private final Object lock = new Object();
        private final AtomicBoolean stopExecuted = new AtomicBoolean(false);
        private int activeReads;
        private int activeStops;
        private boolean stopRequested;
        private boolean closeRequested;
        private boolean released;
        private boolean releaseFinished;

        AndroidAudioSession(AudioRecord record, int sampleRate) {
            this.record = record;
            // Cap each AudioRecord.read() to ~20ms (320 shorts at 16kHz, min 256)
            // for responsive UI metering without changing the ring buffer size.
            this.maxReadShorts = Math.max(256, sampleRate / 50);
        }

        @Override
        public int read(short[] destination, int offsetInShorts, int sizeInShorts)
                throws CaptureException {
            if (destination == null || offsetInShorts < 0 || sizeInShorts < 0
                    || offsetInShorts > destination.length - sizeInShorts) {
                throw new IllegalArgumentException("Invalid PCM destination buffer bounds");
            }
            if (sizeInShorts == 0) {
                return 0;
            }
            synchronized (lock) {
                if (stopRequested || closeRequested || released) {
                    return -1;
                }
                activeReads++;
            }
            try {
                int readSize = Math.min(sizeInShorts, maxReadShorts);
                int count = record.read(destination, offsetInShorts, readSize);
                if (count < 0) {
                    if (isStopOrCloseRequested()) {
                        return -1;
                    }
                    throw new CaptureException(
                            CaptureException.Reason.READ_FAILED,
                            "AudioRecord.read failed with code " + count);
                }
                return count;
            } catch (CaptureException e) {
                throw e;
            } catch (RuntimeException e) {
                if (isStopOrCloseRequested()) {
                    return -1;
                }
                throw new CaptureException(
                        CaptureException.Reason.READ_FAILED,
                        "AudioRecord.read failed unexpectedly",
                        e);
            } finally {
                boolean shouldRelease;
                synchronized (lock) {
                    activeReads--;
                    shouldRelease = markReleaseIfReadyLocked();
                }
                if (shouldRelease) {
                    releaseRecordQuietly();
                }
            }
        }

        @Override
        public void stop() {
            synchronized (lock) {
                if (closeRequested || released) {
                    return;
                }
                stopRequested = true;
                activeStops++;
            }
            try {
                stopRecordQuietly();
            } finally {
                boolean shouldRelease;
                synchronized (lock) {
                    activeStops--;
                    shouldRelease = markReleaseIfReadyLocked();
                }
                if (shouldRelease) {
                    releaseRecordQuietly();
                }
            }
        }

        @Override
        public void close() {
            boolean performStop = false;
            synchronized (lock) {
                if (closeRequested) {
                    awaitReleaseFinishedLocked(RELEASE_WAIT_TIMEOUT_MS);
                    return;
                }
                closeRequested = true;
                if (!stopRequested) {
                    stopRequested = true;
                    performStop = true;
                    activeStops++;
                }
            }
            if (performStop) {
                try {
                    stopRecordQuietly();
                } finally {
                    synchronized (lock) {
                        activeStops--;
                    }
                }
            }
            boolean shouldRelease;
            synchronized (lock) {
                shouldRelease = markReleaseIfReadyLocked();
            }
            if (shouldRelease) {
                releaseRecordQuietly();
            } else {
                synchronized (lock) {
                    awaitReleaseFinishedLocked(RELEASE_WAIT_TIMEOUT_MS);
                }
            }
        }

        private void awaitReleaseFinishedLocked(long timeoutMs) {
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (!releaseFinished) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMs = remainingNanos / 1_000_000L;
                int waitNs = (int) (remainingNanos % 1_000_000L);
                try {
                    lock.wait(waitMs, waitNs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        private boolean isStopOrCloseRequested() {
            synchronized (lock) {
                return stopRequested || closeRequested;
            }
        }

        private boolean markReleaseIfReadyLocked() {
            if (closeRequested && activeReads == 0 && activeStops == 0 && !released) {
                released = true;
                return true;
            }
            return false;
        }

        private void stopRecordQuietly() {
            if (!stopExecuted.compareAndSet(false, true)) {
                return;
            }
            try {
                if (record.getState() == AudioRecord.STATE_INITIALIZED
                        && record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            } catch (IllegalStateException ignored) {
                // Already stopped or released concurrently.
            }
        }

        private void releaseRecordQuietly() {
            try {
                record.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "AudioRecord.release failed", e);
            } finally {
                synchronized (lock) {
                    releaseFinished = true;
                    lock.notifyAll();
                }
            }
        }
    }
}
