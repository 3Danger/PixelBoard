package com.akshaykadam.pixelboard.extension.gigaam.streaming;

import com.akshaykadam.pixelboard.extension.gigaam.core.StreamingConfig;
import com.akshaykadam.pixelboard.extension.gigaam.core.StreamingVadWindow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Java Producer/Consumer streaming dictation session.
 *
 * <p>Starts microphone capture immediately without waiting for model pre-warm, assembles
 * partial PCM-16 reads into {@link StreamingConfig#getVadFrameSize()} float frames, applies
 * bounded {@code DROP_OLDEST} queueing with deterministic buffer zeroing, runs lazy one-shot
 * VAD reset on the first frame, deduplicates drafts, prefixes subsequent phrases with a space,
 * and serializes capture/focus release across overlapping sessions.</p>
 */
public final class GigaAmStreamingSession {
    private static final float PCM16_SCALE = 32768f;
    private static final double MIN_LEVEL_DBFS = -52.0;
    private static final double MAX_LEVEL_DBFS = -10.0;
    private static final double LEVEL_DBFS_RANGE = MAX_LEVEL_DBFS - MIN_LEVEL_DBFS;
    private static final double MIN_RMS = 1e-6;
    private static final double MIN_DT_SEC = 0.005;
    private static final double MAX_DT_SEC = 0.1;
    private static final double TAU_ATTACK_SEC = 0.035;
    private static final double TAU_DECAY_SEC = 0.160;
    private static final float LEVEL_SNAP_FLOOR = 0.001f;
    private static final long AUDIO_LEVEL_EMIT_INTERVAL_NS = 16_000_000L;
    private static final long MILLIS_PER_SECOND = 1_000L;
    private static final long RELEASE_WAIT_TIMEOUT_MS = 2_000L;
    private static final int ZERO_READ_YIELD_THRESHOLD = 2;
    private static final long ZERO_READ_BACKOFF_MS = 2L;
    private static final ReleaseGate DEFAULT_RELEASE_GATE = new ReleaseGate();
    private static final ExecutorService STOP_EXECUTOR = Executors.newCachedThreadPool(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable, "gigaam-capture-stop");
                    thread.setDaemon(true);
                    return thread;
                }
            });

    /** Thin bridge to VAD and ASR inference executed on the consumer thread. */
    public interface EngineBridge {
        float evaluateVad(float[] frame512, boolean resetFirst) throws Exception;

        String transcribe(float[] samples) throws Exception;
    }

    /** Privacy-safe failure categories reported to {@link SessionListener#onFailed(FailureReason)}. */
    public enum FailureReason {
        PERMISSION_DENIED,
        DEVICE_BUSY,
        CAPTURE_INIT_FAILED,
        CAPTURE_READ_FAILED,
        ENGINE_ERROR
    }

    /** Ordered callbacks emitted strictly from the consumer thread until terminal state. */
    public interface SessionListener {
        void onDraftUpdated(String draft);

        void onPhraseCommitted(String phrase);

        void onCompleted();

        void onFailed(FailureReason reason);
    }

    /** Optional normalized audio level callback emitted from the producer thread (~60Hz max). */
    public interface AudioLevelListener {
        void onAudioLevel(float level01);
    }

    interface EvictionObserver {
        void onEvicted(float[] evictedFrame);
    }

    private final GigaAmAudioCapturePort audioCapture;
    private final EngineBridge engineBridge;
    private final StreamingConfig config;
    private final SessionListener listener;
    private final AudioLevelListener audioLevelListener;
    private final ReleaseGate releaseGate;
    private final EvictionObserver evictionObserver;
    private final int maxQueuedChunks;
    private final int frameSize;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean terminalEmitted = new AtomicBoolean(false);
    private final AtomicReference<FailureReason> pendingFailure = new AtomicReference<>();
    private final AtomicLong droppedChunks = new AtomicLong(0L);
    private final CountDownLatch captureReleasedLatch = new CountDownLatch(1);

    private final Object captureLock = new Object();
    private GigaAmAudioCapturePort.FocusHandle focusHandle;
    private GigaAmAudioCapturePort.Session captureSession;
    private boolean captureClosed;

    private final Object queueLock = new Object();
    private final ArrayDeque<float[]> frameQueue;
    private boolean producerDone;

    private volatile Thread producerThread;
    private volatile Thread consumerThread;

    public GigaAmStreamingSession(
            GigaAmAudioCapturePort audioCapture,
            EngineBridge engineBridge,
            StreamingConfig config,
            SessionListener listener) {
        this(audioCapture, engineBridge, config, listener, null, DEFAULT_RELEASE_GATE, null);
    }

    public GigaAmStreamingSession(
            GigaAmAudioCapturePort audioCapture,
            EngineBridge engineBridge,
            StreamingConfig config,
            SessionListener listener,
            AudioLevelListener audioLevelListener) {
        this(
                audioCapture,
                engineBridge,
                config,
                listener,
                audioLevelListener,
                DEFAULT_RELEASE_GATE,
                null);
    }

    GigaAmStreamingSession(
            GigaAmAudioCapturePort audioCapture,
            EngineBridge engineBridge,
            StreamingConfig config,
            SessionListener listener,
            ReleaseGate releaseGate,
            EvictionObserver evictionObserver) {
        this(
                audioCapture,
                engineBridge,
                config,
                listener,
                null,
                releaseGate,
                evictionObserver);
    }

    GigaAmStreamingSession(
            GigaAmAudioCapturePort audioCapture,
            EngineBridge engineBridge,
            StreamingConfig config,
            SessionListener listener,
            AudioLevelListener audioLevelListener,
            ReleaseGate releaseGate,
            EvictionObserver evictionObserver) {
        if (audioCapture == null) {
            throw new IllegalArgumentException("audioCapture must not be null");
        }
        if (engineBridge == null) {
            throw new IllegalArgumentException("engineBridge must not be null");
        }
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        if (listener == null) {
            throw new IllegalArgumentException("listener must not be null");
        }
        this.audioCapture = audioCapture;
        this.engineBridge = engineBridge;
        this.config = config;
        this.listener = listener;
        this.audioLevelListener = audioLevelListener;
        this.releaseGate = releaseGate != null ? releaseGate : DEFAULT_RELEASE_GATE;
        this.evictionObserver = evictionObserver;
        this.maxQueuedChunks = config.getMaxQueuedChunks();
        this.frameSize = config.getVadFrameSize();
        this.frameQueue = new ArrayDeque<>(maxQueuedChunks);
    }

    /** Starts producer and consumer threads immediately. Returns {@code false} if already started. */
    public boolean start() {
        if (!started.compareAndSet(false, true)) {
            return false;
        }
        if (cancelled.get()) {
            markProducerDone();
            captureReleasedLatch.countDown();
            return false;
        }
        Thread producer = new Thread(new Runnable() {
            @Override
            public void run() {
                runProducer();
            }
        }, "gigaam-audio-producer");
        producer.setDaemon(true);
        Thread consumer = new Thread(new Runnable() {
            @Override
            public void run() {
                runConsumer();
            }
        }, "gigaam-asr-consumer");
        consumer.setDaemon(true);
        this.producerThread = producer;
        this.consumerThread = consumer;
        consumer.start();
        producer.start();
        return true;
    }

    /** Gracefully stops capture, drains queued audio, commits tail speech, and completes. */
    public void stop() {
        stopRequested.set(true);
        stopCaptureHandle();
    }

    /** Cancels dictation, drains and zeroes queued PCM immediately, and suppresses late callbacks. */
    public void cancel() {
        cancelled.set(true);
        stopRequested.set(true);
        releaseGate.wakeWaiters();
        drainAndZeroQueue();
        stopCaptureHandle();
        wakeConsumer();
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public long getDroppedChunkCount() {
        return droppedChunks.get();
    }

    private void runProducer() {
        CountDownLatch gateSlot = null;
        short[] readBuffer = new short[Math.max(frameSize * 2, frameSize)];
        float[] partialFrame = new float[frameSize];
        int partialPos = 0;
        long totalSamplesRead = 0L;
        long maxSessionSamples = config.getMaxSessionSamples();
        int sampleRate = config.getSampleRate();
        float smoothedLevel = 0f;
        long lastLevelEmitNanos = 0L;
        boolean levelEmittedOnce = false;
        try {
            if (shouldAbortCapture()) {
                return;
            }
            gateSlot = releaseGate.waitAndClaim(RELEASE_WAIT_TIMEOUT_MS, cancelled);
            if (shouldAbortCapture()) {
                return;
            }
            GigaAmAudioCapturePort.FocusHandle acquiredFocus = audioCapture.requestExclusiveFocus();
            if (!registerFocusHandle(acquiredFocus)) {
                closeFocusQuietly(acquiredFocus);
                return;
            }
            if (shouldAbortCapture()) {
                return;
            }
            GigaAmAudioCapturePort.Session openedSession =
                    audioCapture.openSession(config.getSampleRate());
            if (!registerCaptureSession(openedSession)) {
                stopAndCloseSessionQuietly(openedSession);
                return;
            }

            int consecutiveZeroReads = 0;
            while (!shouldAbortCapture() && totalSamplesRead < maxSessionSamples) {
                long remaining = maxSessionSamples - totalSamplesRead;
                int toRead = (int) Math.min(readBuffer.length, remaining);
                int readCount = openedSession.read(readBuffer, 0, toRead);
                if (readCount < 0) {
                    break;
                }
                if (readCount == 0) {
                    consecutiveZeroReads++;
                    if (consecutiveZeroReads <= ZERO_READ_YIELD_THRESHOLD) {
                        Thread.yield();
                    } else {
                        try {
                            Thread.sleep(ZERO_READ_BACKOFF_MS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    continue;
                }
                consecutiveZeroReads = 0;
                try {
                    if (audioLevelListener != null
                            && !shouldAbortCapture()
                            && !terminalEmitted.get()) {
                        long sumSq = 0L;
                        for (int i = 0; i < readCount; i++) {
                            int sample = readBuffer[i];
                            sumSq += (long) sample * (long) sample;
                        }
                        double rms = Math.sqrt((double) sumSq / (double) readCount) / 32768.0;
                        double dbfs = 20.0 * Math.log10(Math.max(rms, MIN_RMS));
                        double normalized = (dbfs - MIN_LEVEL_DBFS) / LEVEL_DBFS_RANGE;
                        double rawLevel = normalized < 0.0
                                ? 0.0
                                : (normalized > 1.0 ? 1.0 : normalized);
                        double dtSec = (double) readCount / (double) sampleRate;
                        if (dtSec < MIN_DT_SEC) {
                            dtSec = MIN_DT_SEC;
                        } else if (dtSec > MAX_DT_SEC) {
                            dtSec = MAX_DT_SEC;
                        }
                        double tau = rawLevel > smoothedLevel ? TAU_ATTACK_SEC : TAU_DECAY_SEC;
                        double alpha = 1.0 - Math.exp(-dtSec / tau);
                        smoothedLevel = (float) (smoothedLevel + (rawLevel - smoothedLevel) * alpha);
                        if (smoothedLevel < LEVEL_SNAP_FLOOR) {
                            smoothedLevel = 0f;
                        } else if (smoothedLevel > 1f) {
                            smoothedLevel = 1f;
                        }
                        long nowNanos = System.nanoTime();
                        if (!levelEmittedOnce
                                || (nowNanos - lastLevelEmitNanos) >= AUDIO_LEVEL_EMIT_INTERVAL_NS) {
                            levelEmittedOnce = true;
                            lastLevelEmitNanos = nowNanos;
                            if (!shouldAbortCapture() && !terminalEmitted.get()) {
                                try {
                                    audioLevelListener.onAudioLevel(smoothedLevel);
                                } catch (Throwable ignored) {
                                    // Never let UI level callbacks disrupt audio capture.
                                }
                            }
                        }
                    }
                    int index = 0;
                    while (index < readCount && !cancelled.get()) {
                        int copyCount = Math.min(readCount - index, frameSize - partialPos);
                        for (int i = 0; i < copyCount; i++) {
                            partialFrame[partialPos + i] = readBuffer[index + i] / PCM16_SCALE;
                        }
                        partialPos += copyCount;
                        index += copyCount;
                        totalSamplesRead += copyCount;
                        if (partialPos == frameSize) {
                            enqueueFrame(partialFrame);
                            partialFrame = new float[frameSize];
                            partialPos = 0;
                        }
                    }
                } finally {
                    Arrays.fill(readBuffer, 0, readCount, (short) 0);
                }
            }

            if (!cancelled.get() && partialPos > 0) {
                Arrays.fill(partialFrame, partialPos, frameSize, 0f);
                enqueueFrame(partialFrame);
                partialFrame = null;
            }
        } catch (GigaAmAudioCapturePort.CaptureException e) {
            if (!cancelled.get()) {
                pendingFailure.compareAndSet(null, mapFailureReason(e.getReason()));
                drainAndZeroQueue();
            }
        } catch (Throwable e) {
            if (!cancelled.get()) {
                pendingFailure.compareAndSet(null, FailureReason.CAPTURE_READ_FAILED);
                drainAndZeroQueue();
            }
        } finally {
            Arrays.fill(readBuffer, (short) 0);
            if (partialFrame != null) {
                Arrays.fill(partialFrame, 0f);
            }
            try {
                closeCaptureAndFocus();
            } finally {
                releaseGate.release(gateSlot);
                captureReleasedLatch.countDown();
                markProducerDone();
            }
        }
    }

    private void runConsumer() {
        StreamingVadWindow vadWindow = new StreamingVadWindow(config);
        boolean vadResetPending = true;
        boolean hasCommittedAnyPhrase = false;
        String lastEmittedDraft = "";
        FailureReason engineFailure = null;
        try {
            while (!cancelled.get() && pendingFailure.get() == null) {
                QueuedFrame next = dequeueNextFrame();
                if (next == null) {
                    break;
                }
                float[] frame = next.frame;
                try {
                    boolean resetFirst = vadResetPending;
                    vadResetPending = false;
                    float speechProbability = engineBridge.evaluateVad(frame, resetFirst);
                    if (cancelled.get() || pendingFailure.get() != null) {
                        break;
                    }
                    StreamingVadWindow.WindowAction action =
                            vadWindow.processFrame(frame, speechProbability, next.lagMs);
                    if (action instanceof StreamingVadWindow.WindowAction.EvaluateDraft) {
                        float[] samples =
                                ((StreamingVadWindow.WindowAction.EvaluateDraft) action).getSamples();
                        try {
                            String raw = engineBridge.transcribe(samples);
                            if (cancelled.get() || pendingFailure.get() != null) {
                                break;
                            }
                            lastEmittedDraft = handleDraft(
                                    raw, hasCommittedAnyPhrase, lastEmittedDraft);
                        } finally {
                            Arrays.fill(samples, 0f);
                        }
                    } else if (action instanceof StreamingVadWindow.WindowAction.CommitPhrase) {
                        float[] samples =
                                ((StreamingVadWindow.WindowAction.CommitPhrase) action).getSamples();
                        try {
                            String raw = engineBridge.transcribe(samples);
                            if (cancelled.get() || pendingFailure.get() != null) {
                                break;
                            }
                            CommitResult result = handleCommit(
                                    raw, hasCommittedAnyPhrase, lastEmittedDraft);
                            hasCommittedAnyPhrase = result.hasCommittedAnyPhrase;
                            lastEmittedDraft = result.lastEmittedDraft;
                        } finally {
                            Arrays.fill(samples, 0f);
                        }
                    }
                } finally {
                    Arrays.fill(frame, 0f);
                }
            }

            if (!cancelled.get() && pendingFailure.get() == null) {
                float[] tailSamples = vadWindow.finish();
                if (tailSamples != null) {
                    try {
                        String raw = engineBridge.transcribe(tailSamples);
                        if (!cancelled.get() && pendingFailure.get() == null) {
                            CommitResult result = handleCommit(
                                    raw, hasCommittedAnyPhrase, lastEmittedDraft);
                            hasCommittedAnyPhrase = result.hasCommittedAnyPhrase;
                            lastEmittedDraft = result.lastEmittedDraft;
                        }
                    } finally {
                        Arrays.fill(tailSamples, 0f);
                    }
                } else if (!lastEmittedDraft.isEmpty() && !cancelled.get()) {
                    lastEmittedDraft = "";
                    emitDraftUpdated("");
                }
            }
        } catch (Throwable e) {
            if (!cancelled.get()) {
                engineFailure = FailureReason.ENGINE_ERROR;
                pendingFailure.compareAndSet(null, FailureReason.ENGINE_ERROR);
                stopRequested.set(true);
                stopCaptureHandle();
                drainAndZeroQueue();
            }
        } finally {
            vadWindow.clear();
            drainAndZeroQueue();
        }

        if (cancelled.get()) {
            return;
        }
        awaitCaptureReleased();
        if (cancelled.get()) {
            return;
        }
        FailureReason failure = engineFailure != null ? engineFailure : pendingFailure.get();
        if (failure != null) {
            emitFailed(failure);
        } else {
            emitCompleted();
        }
    }

    private String handleDraft(
            String rawTranscript,
            boolean hasCommittedAnyPhrase,
            String lastEmittedDraft) {
        String trimmed = rawTranscript == null ? "" : rawTranscript.trim();
        if (trimmed.isEmpty()) {
            if (!lastEmittedDraft.isEmpty()) {
                emitDraftUpdated("");
                return "";
            }
            return lastEmittedDraft;
        }
        String formatted = hasCommittedAnyPhrase ? " " + trimmed : trimmed;
        if (!formatted.equals(lastEmittedDraft)) {
            emitDraftUpdated(formatted);
            return formatted;
        }
        return lastEmittedDraft;
    }

    private CommitResult handleCommit(
            String rawTranscript,
            boolean hasCommittedAnyPhrase,
            String lastEmittedDraft) {
        String trimmed = rawTranscript == null ? "" : rawTranscript.trim();
        if (trimmed.isEmpty()) {
            if (!lastEmittedDraft.isEmpty()) {
                emitDraftUpdated("");
            }
            return new CommitResult(hasCommittedAnyPhrase, "");
        }
        String formatted = hasCommittedAnyPhrase ? " " + trimmed : trimmed;
        emitPhraseCommitted(formatted);
        return new CommitResult(true, "");
    }

    private void emitDraftUpdated(String draft) {
        if (!cancelled.get() && !terminalEmitted.get() && pendingFailure.get() == null) {
            listener.onDraftUpdated(draft);
        }
    }

    private void emitPhraseCommitted(String phrase) {
        if (!cancelled.get() && !terminalEmitted.get() && pendingFailure.get() == null) {
            listener.onPhraseCommitted(phrase);
        }
    }

    private void emitCompleted() {
        if (!cancelled.get() && terminalEmitted.compareAndSet(false, true)) {
            listener.onCompleted();
        }
    }

    private void emitFailed(FailureReason reason) {
        if (!cancelled.get() && terminalEmitted.compareAndSet(false, true)) {
            listener.onFailed(reason);
        }
    }

    private void enqueueFrame(float[] frame) {
        float[] evicted = null;
        boolean zeroNow = false;
        synchronized (queueLock) {
            if (cancelled.get() || pendingFailure.get() != null) {
                zeroNow = true;
            } else {
                if (frameQueue.size() >= maxQueuedChunks) {
                    evicted = frameQueue.removeFirst();
                    droppedChunks.incrementAndGet();
                }
                frameQueue.addLast(frame);
                queueLock.notifyAll();
            }
        }
        if (evicted != null) {
            Arrays.fill(evicted, 0f);
            if (evictionObserver != null) {
                evictionObserver.onEvicted(evicted);
            }
        }
        if (zeroNow) {
            Arrays.fill(frame, 0f);
        }
    }

    private QueuedFrame dequeueNextFrame() {
        synchronized (queueLock) {
            while (frameQueue.isEmpty()
                    && !producerDone
                    && !cancelled.get()
                    && pendingFailure.get() == null) {
                try {
                    queueLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            if (cancelled.get() || pendingFailure.get() != null || frameQueue.isEmpty()) {
                return null;
            }
            float[] frame = frameQueue.removeFirst();
            long queuedRemaining = frameQueue.size();
            long lagMs = (queuedRemaining * (long) frameSize * MILLIS_PER_SECOND)
                    / config.getSampleRate();
            return new QueuedFrame(frame, lagMs);
        }
    }

    private void drainAndZeroQueue() {
        List<float[]> drained = null;
        synchronized (queueLock) {
            if (!frameQueue.isEmpty()) {
                drained = new ArrayList<>(frameQueue.size());
                while (!frameQueue.isEmpty()) {
                    drained.add(frameQueue.removeFirst());
                }
            }
            queueLock.notifyAll();
        }
        if (drained != null) {
            for (float[] frame : drained) {
                Arrays.fill(frame, 0f);
            }
        }
    }

    private void markProducerDone() {
        synchronized (queueLock) {
            producerDone = true;
            queueLock.notifyAll();
        }
    }

    private void wakeConsumer() {
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
    }

    private boolean shouldAbortCapture() {
        return stopRequested.get() || cancelled.get() || pendingFailure.get() != null;
    }

    private boolean registerFocusHandle(GigaAmAudioCapturePort.FocusHandle handle) {
        synchronized (captureLock) {
            if (captureClosed || shouldAbortCapture()) {
                return false;
            }
            focusHandle = handle;
            return true;
        }
    }

    private boolean registerCaptureSession(GigaAmAudioCapturePort.Session session) {
        synchronized (captureLock) {
            if (captureClosed || shouldAbortCapture()) {
                return false;
            }
            captureSession = session;
            return true;
        }
    }

    private void stopCaptureHandle() {
        final GigaAmAudioCapturePort.Session session;
        synchronized (captureLock) {
            session = captureSession;
        }
        if (session == null) {
            return;
        }
        STOP_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    session.stop();
                } catch (Throwable ignored) {
                    // Best-effort unblock of capture read loop off caller/Main thread.
                }
            }
        });
    }

    private void closeCaptureAndFocus() {
        GigaAmAudioCapturePort.Session sessionToClose;
        GigaAmAudioCapturePort.FocusHandle focusToClose;
        synchronized (captureLock) {
            if (captureClosed) {
                return;
            }
            captureClosed = true;
            sessionToClose = captureSession;
            focusToClose = focusHandle;
            captureSession = null;
            focusHandle = null;
        }
        try {
            stopAndCloseSessionQuietly(sessionToClose);
        } finally {
            closeFocusQuietly(focusToClose);
        }
    }

    private void awaitCaptureReleased() {
        try {
            captureReleasedLatch.await(RELEASE_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void stopAndCloseSessionQuietly(GigaAmAudioCapturePort.Session session) {
        if (session == null) {
            return;
        }
        try {
            session.stop();
        } catch (Throwable ignored) {
            // Proceed to close.
        }
        try {
            session.close();
        } catch (Throwable ignored) {
            // Best-effort hardware release.
        }
    }

    private static void closeFocusQuietly(GigaAmAudioCapturePort.FocusHandle handle) {
        if (handle == null) {
            return;
        }
        try {
            handle.close();
        } catch (Throwable ignored) {
            // Best-effort focus release.
        }
    }

    private static FailureReason mapFailureReason(GigaAmAudioCapturePort.CaptureException.Reason reason) {
        if (reason == GigaAmAudioCapturePort.CaptureException.Reason.PERMISSION_DENIED) {
            return FailureReason.PERMISSION_DENIED;
        }
        if (reason == GigaAmAudioCapturePort.CaptureException.Reason.DEVICE_BUSY) {
            return FailureReason.DEVICE_BUSY;
        }
        if (reason == GigaAmAudioCapturePort.CaptureException.Reason.INIT_FAILED) {
            return FailureReason.CAPTURE_INIT_FAILED;
        }
        return FailureReason.CAPTURE_READ_FAILED;
    }

    private static final class QueuedFrame {
        final float[] frame;
        final long lagMs;

        QueuedFrame(float[] frame, long lagMs) {
            this.frame = frame;
            this.lagMs = lagMs;
        }
    }

    private static final class CommitResult {
        final boolean hasCommittedAnyPhrase;
        final String lastEmittedDraft;

        CommitResult(boolean hasCommittedAnyPhrase, String lastEmittedDraft) {
            this.hasCommittedAnyPhrase = hasCommittedAnyPhrase;
            this.lastEmittedDraft = lastEmittedDraft;
        }
    }

    /** Serializes capture/focus release across overlapping sessions to avoid {@code DEVICE_BUSY}. */
    static final class ReleaseGate {
        private final Object lock = new Object();
        private CountDownLatch activeLatch;

        CountDownLatch waitAndClaim(long timeoutMs, AtomicBoolean cancelled) {
            long deadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
            synchronized (lock) {
                while (activeLatch != null && !cancelled.get()) {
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
                if (cancelled.get()) {
                    return null;
                }
                CountDownLatch myLatch = new CountDownLatch(1);
                activeLatch = myLatch;
                return myLatch;
            }
        }

        void wakeWaiters() {
            synchronized (lock) {
                lock.notifyAll();
            }
        }

        void release(CountDownLatch myLatch) {
            if (myLatch == null) {
                return;
            }
            myLatch.countDown();
            synchronized (lock) {
                if (activeLatch == myLatch) {
                    activeLatch = null;
                    lock.notifyAll();
                }
            }
        }
    }
}
