package com.akshaykadam.pixelboard.extension.gigaam.streaming;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.akshaykadam.pixelboard.extension.gigaam.core.StreamingConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/**
 * Pure JVM JUnit 4 tests (no Robolectric, no Android dependencies) for
 * {@link GigaAmStreamingSession}.
 */
public final class GigaAmStreamingSessionTest {
    private static final int SAMPLE_RATE = 16_000;
    private static final int FRAME_SIZE = 512;
    private static final long TIMEOUT_SECONDS = 5L;

    @Test
    public void fullLiveCycleHandlesPartialReadsLazyResetDeduplicationSpacingAndTailCommit()
            throws Exception {
        StreamingConfig config = StreamingConfig.builder()
                .sampleRate(SAMPLE_RATE)
                .vadFrameSize(FRAME_SIZE)
                .preRollMs(0)
                .silenceFinalMs(64)
                .maxWindowMs(2_000)
                .overlapMs(0)
                .draftIntervalMs(64)
                .minSpeechFrames(2)
                .maxSessionDurationMs(300_000L)
                .maxQueuedChunks(32)
                .build();

        // Build 9 frames + 100 trailing samples (= 4708 samples).
        // Frames 0..3: speech (draft on frame 1, duplicate draft on frame 3)
        // Frames 4..5: silence (commit phrase 1 on frame 5)
        // Frames 6..8: speech (draft on frame 7)
        // Frame 9 (zero-padded from 100 samples): speech (draft on frame 9) -> tail commit on stop()
        final short[] pattern = new short[9 * FRAME_SIZE + 100];
        for (int f = 0; f < 9; f++) {
            short value = (short) ((f + 1) * 1000);
            Arrays.fill(pattern, f * FRAME_SIZE, (f + 1) * FRAME_SIZE, value);
        }
        Arrays.fill(pattern, 9 * FRAME_SIZE, pattern.length, (short) 16384);

        final int[] chunkSizes = {200, 312, 512, 100, 412, 512, 700, 324, 512, 512, 512, 100};
        final FakeCapturePort capture = new FakeCapturePort(pattern, chunkSizes, true);

        final List<Boolean> resetFlags = new CopyOnWriteArrayList<>();
        final List<float[]> observedVadFrames = new CopyOnWriteArrayList<>();
        final List<float[]> observedAsrBuffers = new CopyOnWriteArrayList<>();
        final AtomicInteger vadIndex = new AtomicInteger(0);
        final AtomicInteger asrIndex = new AtomicInteger(0);
        final String[] asrOutputs = {
                "привет",
                "привет",      // duplicate draft -> must be deduplicated
                "Привет.",     // commit phrase 1
                "мир",         // draft for phrase 2 -> must get leading " "
                "мир!",        // updated draft for phrase 2 -> leading " "
                "Мир!"         // tail commit on stop() -> leading " "
        };

        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) {
                int idx = vadIndex.getAndIncrement();
                resetFlags.add(resetFirst);
                observedVadFrames.add(frame512);
                if (idx == 9) {
                    // Verify partial trailing frame was zero-padded from 100 samples.
                    assertEquals(16384 / 32768f, frame512[0], 1e-6f);
                    assertEquals(16384 / 32768f, frame512[99], 1e-6f);
                    assertEquals(0f, frame512[100], 0f);
                    assertEquals(0f, frame512[FRAME_SIZE - 1], 0f);
                } else if (idx == 0) {
                    assertEquals(1000 / 32768f, frame512[0], 1e-6f);
                }
                return (idx == 4 || idx == 5) ? 0.0f : 0.9f;
            }

            @Override
            public String transcribe(float[] samples) {
                observedAsrBuffers.add(samples);
                int idx = asrIndex.getAndIncrement();
                return asrOutputs[idx];
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, engine, config, listener, new GigaAmStreamingSession.ReleaseGate(), null);
        assertTrue(session.start());
        assertFalse(session.start());

        assertTrue("Expected capture to deliver all chunks", capture.awaitAllChunksRead());
        session.stop();
        assertTrue("Expected onCompleted", listener.awaitCompleted());

        assertEquals(10, resetFlags.size());
        assertTrue(resetFlags.get(0));
        for (int i = 1; i < resetFlags.size(); i++) {
            assertFalse("VAD reset must fire only on frame 0", resetFlags.get(i));
        }

        assertEquals(Arrays.asList("привет", " мир", " мир!"), listener.drafts);
        assertEquals(Arrays.asList("Привет.", " Мир!"), listener.commits);
        assertTrue(listener.failures.isEmpty());
        assertEquals(1, capture.focusClosedCount.get());
        assertEquals(1, capture.sessionClosedCount.get());

        // Verify all PCM buffers handed to VAD/ASR and read buffers were zeroed.
        for (float[] frame : observedVadFrames) {
            assertAllZero(frame);
        }
        for (float[] buf : observedAsrBuffers) {
            assertAllZero(buf);
        }
        for (short[] readBuf : capture.seenReadBuffers) {
            assertAllZero(readBuf);
        }
    }

    @Test
    public void silenceEmitsNoDraftsOrCommitsAndCompletesCleanly() throws Exception {
        StreamingConfig config = baseConfig(32);
        short[] audio = new short[FRAME_SIZE * 5];
        Arrays.fill(audio, (short) 100);
        FakeCapturePort capture = new FakeCapturePort(audio, new int[] {FRAME_SIZE}, false);
        AtomicInteger transcribeCalls = new AtomicInteger(0);
        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) {
                return 0.0f;
            }

            @Override
            public String transcribe(float[] samples) {
                transcribeCalls.incrementAndGet();
                return "should not happen";
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, engine, config, listener, new GigaAmStreamingSession.ReleaseGate(), null);
        session.start();
        assertTrue(listener.awaitCompleted());

        assertEquals(0, transcribeCalls.get());
        assertTrue(listener.drafts.isEmpty());
        assertTrue(listener.commits.isEmpty());
        assertTrue(listener.failures.isEmpty());
        assertEquals(1, capture.focusClosedCount.get());
        assertEquals(1, capture.sessionClosedCount.get());
    }

    @Test
    public void phantomDraftFollowedByEmptyCommitClearsDraftWithoutSpacePrefixLeak()
            throws Exception {
        StreamingConfig config = StreamingConfig.builder()
                .sampleRate(SAMPLE_RATE)
                .vadFrameSize(FRAME_SIZE)
                .preRollMs(0)
                .silenceFinalMs(64)
                .maxWindowMs(2_000)
                .overlapMs(0)
                .draftIntervalMs(64)
                .minSpeechFrames(2)
                .maxSessionDurationMs(300_000L)
                .maxQueuedChunks(32)
                .build();

        short[] audio = new short[FRAME_SIZE * 7];
        Arrays.fill(audio, (short) 2000);
        FakeCapturePort capture = new FakeCapturePort(audio, new int[] {FRAME_SIZE}, false);

        final AtomicInteger vadIdx = new AtomicInteger(0);
        final AtomicInteger asrIdx = new AtomicInteger(0);
        final String[] outputs = {"phantom", "   ", "re", "real"};

        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) {
                int idx = vadIdx.getAndIncrement();
                return (idx == 2 || idx == 3) ? 0.0f : 0.9f;
            }

            @Override
            public String transcribe(float[] samples) {
                return outputs[asrIdx.getAndIncrement()];
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, engine, config, listener, new GigaAmStreamingSession.ReleaseGate(), null);
        session.start();
        assertTrue(listener.awaitCompleted());

        assertEquals(Arrays.asList("phantom", "", "re"), listener.drafts);
        assertEquals(Collections.singletonList("real"), listener.commits);
        assertTrue(listener.failures.isEmpty());
    }

    @Test
    public void cancelDiscardsTailZeroesQueuedBuffersAndSuppressesLateCallbacks() throws Exception {
        StreamingConfig config = baseConfig(16);
        final CountDownLatch consumerEnteredVad = new CountDownLatch(1);
        final CountDownLatch releaseConsumer = new CountDownLatch(1);
        final CountDownLatch consumerExited = new CountDownLatch(1);
        final CountDownLatch framesEnqueued = new CountDownLatch(1);
        final AtomicInteger readCount = new AtomicInteger(0);

        final FakeCapturePort capture = new FakeCapturePort(null, null, false) {
            @Override
            public int nextRead(short[] dest, int offset, int size) {
                int idx = readCount.getAndIncrement();
                if (idx >= 5) {
                    return -1;
                }
                int count = Math.min(size, FRAME_SIZE);
                Arrays.fill(dest, offset, offset + count, (short) ((idx + 1) * 500));
                if (idx == 4) {
                    framesEnqueued.countDown();
                }
                return count;
            }
        };

        final AtomicReference<float[]> inFlightFrame = new AtomicReference<>();
        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) throws Exception {
                if (inFlightFrame.compareAndSet(null, frame512)) {
                    consumerEnteredVad.countDown();
                    releaseConsumer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
                return 0.9f;
            }

            @Override
            public String transcribe(float[] samples) {
                return "stale transcript";
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, engine, config, listener, new GigaAmStreamingSession.ReleaseGate(), null);
        session.start();

        assertTrue(consumerEnteredVad.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(framesEnqueued.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        session.cancel();
        releaseConsumer.countDown();
        assertTrue(capture.awaitClosed());
        // Wait briefly for consumer thread to finish finally cleanup deterministically.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (isAllZero(inFlightFrame.get())) {
                consumerExited.countDown();
                break;
            }
            Thread.yield();
        }
        assertTrue("Expected in-flight frame to be zeroed", consumerExited.getCount() == 0);
        assertAllZero(inFlightFrame.get());
        for (short[] readBuf : capture.seenReadBuffers) {
            assertAllZero(readBuf);
        }
        assertTrue(listener.drafts.isEmpty());
        assertTrue(listener.commits.isEmpty());
        assertEquals(0, listener.completedCount.get());
        assertTrue(listener.failures.isEmpty());
        assertEquals(1, capture.focusClosedCount.get());
        assertEquals(1, capture.sessionClosedCount.get());
    }

    @Test
    public void dropOldestOverflowZeroesEvictedBuffersAndNeverBlocksProducer() throws Exception {
        StreamingConfig config = baseConfig(4);
        final CountDownLatch consumerBlocked = new CountDownLatch(1);
        final CountDownLatch releaseConsumer = new CountDownLatch(1);
        final CountDownLatch producerPushedAll = new CountDownLatch(1);
        final List<float[]> evictedFrames = new CopyOnWriteArrayList<>();
        final List<Short> processedTags = new CopyOnWriteArrayList<>();
        final AtomicInteger producedFrames = new AtomicInteger(0);

        final FakeCapturePort capture = new FakeCapturePort(null, null, false) {
            @Override
            public int nextRead(short[] dest, int offset, int size) {
                int idx = producedFrames.getAndIncrement();
                if (idx == 1) {
                    try {
                        consumerBlocked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }
                if (idx >= 12) {
                    producerPushedAll.countDown();
                    return -1;
                }
                int count = Math.min(size, FRAME_SIZE);
                Arrays.fill(dest, offset, offset + count, (short) (idx + 1));
                return count;
            }
        };

        final AtomicBoolean firstFrame = new AtomicBoolean(true);
        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) throws Exception {
                short tag = (short) Math.round(frame512[0] * 32768f);
                processedTags.add(tag);
                if (firstFrame.compareAndSet(true, false)) {
                    consumerBlocked.countDown();
                    releaseConsumer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
                return 0.0f;
            }

            @Override
            public String transcribe(float[] samples) {
                return "";
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture,
                engine,
                config,
                listener,
                new GigaAmStreamingSession.ReleaseGate(),
                new GigaAmStreamingSession.EvictionObserver() {
                    @Override
                    public void onEvicted(float[] evictedFrame) {
                        assertAllZero(evictedFrame);
                        evictedFrames.add(evictedFrame);
                    }
                });

        session.start();
        assertTrue(consumerBlocked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue("Producer must finish without blocking on full queue",
                producerPushedAll.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        releaseConsumer.countDown();
        assertTrue(listener.awaitCompleted());

        assertEquals(7, evictedFrames.size());
        assertEquals(7L, session.getDroppedChunkCount());
        for (float[] evicted : evictedFrames) {
            assertAllZero(evicted);
        }
        assertEquals(
                Arrays.asList(
                        Short.valueOf((short) 1),
                        Short.valueOf((short) 9),
                        Short.valueOf((short) 10),
                        Short.valueOf((short) 11),
                        Short.valueOf((short) 12)),
                processedTags);
        assertTrue(listener.failures.isEmpty());
    }

    @Test
    public void capturePermissionDeniedReadFailedAndEngineErrorEmitFailedAndReleaseResources()
            throws Exception {
        // PERMISSION_DENIED on openSession
        FakeCapturePort permCapture = FakeCapturePort.failingOpen(
                GigaAmAudioCapturePort.CaptureException.Reason.PERMISSION_DENIED);
        RecordingListener permListener = new RecordingListener();
        GigaAmStreamingSession permSession = new GigaAmStreamingSession(
                permCapture,
                noopEngine(),
                baseConfig(8),
                permListener,
                new GigaAmStreamingSession.ReleaseGate(),
                null);
        permSession.start();
        assertTrue(permListener.awaitFailed());
        assertEquals(
                Collections.singletonList(GigaAmStreamingSession.FailureReason.PERMISSION_DENIED),
                permListener.failures);
        assertEquals(0, permListener.completedCount.get());
        assertEquals(1, permCapture.focusClosedCount.get());
        assertEquals(0, permCapture.sessionClosedCount.get());

        // READ_FAILED mid-stream
        FakeCapturePort readFailCapture = new FakeCapturePort(null, null, false) {
            @Override
            public int nextRead(short[] dest, int offset, int size)
                    throws GigaAmAudioCapturePort.CaptureException {
                throw new GigaAmAudioCapturePort.CaptureException(
                        GigaAmAudioCapturePort.CaptureException.Reason.READ_FAILED,
                        "boom");
            }
        };
        RecordingListener readFailListener = new RecordingListener();
        GigaAmStreamingSession readFailSession = new GigaAmStreamingSession(
                readFailCapture,
                noopEngine(),
                baseConfig(8),
                readFailListener,
                new GigaAmStreamingSession.ReleaseGate(),
                null);
        readFailSession.start();
        assertTrue(readFailListener.awaitFailed());
        assertEquals(
                Collections.singletonList(GigaAmStreamingSession.FailureReason.CAPTURE_READ_FAILED),
                readFailListener.failures);
        assertEquals(1, readFailCapture.focusClosedCount.get());
        assertEquals(1, readFailCapture.sessionClosedCount.get());

        // ENGINE_ERROR inside transcribe
        short[] audio = new short[FRAME_SIZE * 4];
        Arrays.fill(audio, (short) 4000);
        FakeCapturePort engineErrCapture = new FakeCapturePort(audio, new int[] {FRAME_SIZE}, true);
        GigaAmStreamingSession.EngineBridge failingEngine =
                new GigaAmStreamingSession.EngineBridge() {
                    @Override
                    public float evaluateVad(float[] frame512, boolean resetFirst) {
                        return 0.9f;
                    }

                    @Override
                    public String transcribe(float[] samples) {
                        throw new IllegalStateException("onnx crash");
                    }
                };
        RecordingListener engineErrListener = new RecordingListener();
        GigaAmStreamingSession engineErrSession = new GigaAmStreamingSession(
                engineErrCapture,
                failingEngine,
                StreamingConfig.builder()
                        .sampleRate(SAMPLE_RATE)
                        .vadFrameSize(FRAME_SIZE)
                        .preRollMs(0)
                        .silenceFinalMs(64)
                        .maxWindowMs(2_000)
                        .overlapMs(0)
                        .draftIntervalMs(32)
                        .minSpeechFrames(2)
                        .maxSessionDurationMs(300_000L)
                        .maxQueuedChunks(8)
                        .build(),
                engineErrListener,
                new GigaAmStreamingSession.ReleaseGate(),
                null);
        engineErrSession.start();
        assertTrue(engineErrListener.awaitFailed());
        assertEquals(
                Collections.singletonList(GigaAmStreamingSession.FailureReason.ENGINE_ERROR),
                engineErrListener.failures);
        assertEquals(1, engineErrCapture.focusClosedCount.get());
        assertEquals(1, engineErrCapture.sessionClosedCount.get());
    }

    @Test
    public void safetyDurationCapGracefullyStopsZeroPadsAndCommitsTail() throws Exception {
        StreamingConfig defaultConfig = new StreamingConfig();
        assertEquals(300_000L, defaultConfig.getMaxSessionDurationMs());
        assertEquals(4_800_000L, defaultConfig.getMaxSessionSamples());

        // 50 ms at 16 kHz = 800 samples -> 1 full 512 frame + 1 zero-padded 288-sample frame.
        StreamingConfig cappedConfig = StreamingConfig.builder()
                .sampleRate(SAMPLE_RATE)
                .vadFrameSize(FRAME_SIZE)
                .preRollMs(0)
                .silenceFinalMs(64)
                .maxWindowMs(2_000)
                .overlapMs(0)
                .draftIntervalMs(1_000)
                .minSpeechFrames(2)
                .maxSessionDurationMs(50L)
                .maxQueuedChunks(8)
                .build();

        final AtomicInteger totalDelivered = new AtomicInteger(0);
        FakeCapturePort capture = new FakeCapturePort(null, null, false) {
            @Override
            public int nextRead(short[] dest, int offset, int size) {
                totalDelivered.addAndGet(size);
                Arrays.fill(dest, offset, offset + size, (short) 8192);
                return size;
            }
        };

        final AtomicInteger framesSeen = new AtomicInteger(0);
        final AtomicReference<float[]> secondFrameCopy = new AtomicReference<>();
        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) {
                int idx = framesSeen.getAndIncrement();
                if (idx == 1) {
                    secondFrameCopy.set(Arrays.copyOf(frame512, frame512.length));
                }
                return 0.9f;
            }

            @Override
            public String transcribe(float[] samples) {
                return "capped tail";
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture,
                engine,
                cappedConfig,
                listener,
                new GigaAmStreamingSession.ReleaseGate(),
                null);
        session.start();
        assertTrue(listener.awaitCompleted());

        assertEquals(800, totalDelivered.get());
        assertEquals(2, framesSeen.get());
        float[] tailFrame = secondFrameCopy.get();
        assertEquals(8192 / 32768f, tailFrame[287], 1e-6f);
        assertEquals(0f, tailFrame[288], 0f);
        assertEquals(0f, tailFrame[FRAME_SIZE - 1], 0f);
        assertEquals(Collections.singletonList("capped tail"), listener.commits);
        assertEquals(1, capture.focusClosedCount.get());
        assertEquals(1, capture.sessionClosedCount.get());
    }

    @Test
    public void rapidStopAndStartSerializesCaptureReleaseAcrossSessions() throws Exception {
        GigaAmStreamingSession.ReleaseGate gate = new GigaAmStreamingSession.ReleaseGate();
        final CountDownLatch firstOpened = new CountDownLatch(1);
        final CountDownLatch firstCloseEntered = new CountDownLatch(1);
        final CountDownLatch allowFirstClose = new CountDownLatch(1);
        final AtomicBoolean firstClosed = new AtomicBoolean(false);
        final AtomicBoolean secondOpenedBeforeFirstClosed = new AtomicBoolean(false);
        final CountDownLatch secondOpened = new CountDownLatch(1);

        FakeCapturePort firstCapture = new FakeCapturePort(null, null, true) {
            @Override
            void onOpen() {
                firstOpened.countDown();
            }

            @Override
            void onBeforeClose() {
                firstCloseEntered.countDown();
                try {
                    allowFirstClose.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                firstClosed.set(true);
            }
        };
        FakeCapturePort secondCapture = new FakeCapturePort(null, null, true) {
            @Override
            void onOpen() {
                if (!firstClosed.get()) {
                    secondOpenedBeforeFirstClosed.set(true);
                }
                secondOpened.countDown();
            }
        };

        RecordingListener listener1 = new RecordingListener();
        RecordingListener listener2 = new RecordingListener();
        GigaAmStreamingSession session1 = new GigaAmStreamingSession(
                firstCapture, noopEngine(), baseConfig(8), listener1, gate, null);
        GigaAmStreamingSession session2 = new GigaAmStreamingSession(
                secondCapture, noopEngine(), baseConfig(8), listener2, gate, null);

        session1.start();
        assertTrue(firstOpened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        session1.stop();
        assertTrue(firstCloseEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        session2.start();
        assertFalse("Second session must wait for first capture release",
                secondOpened.await(150L, TimeUnit.MILLISECONDS));

        allowFirstClose.countDown();
        assertTrue(listener1.awaitCompleted());
        assertTrue(secondOpened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse(secondOpenedBeforeFirstClosed.get());

        session2.stop();
        assertTrue(listener2.awaitCompleted());
    }

    @Test
    public void errorInConsumerEmitsEngineErrorAndReleasesResources() throws Exception {
        short[] audio = new short[FRAME_SIZE * 2];
        Arrays.fill(audio, (short) 4000);
        FakeCapturePort capture = new FakeCapturePort(audio, new int[] {FRAME_SIZE}, true);
        GigaAmStreamingSession.EngineBridge crashingEngine =
                new GigaAmStreamingSession.EngineBridge() {
                    @Override
                    public float evaluateVad(float[] frame512, boolean resetFirst) {
                        throw new UnsatisfiedLinkError("libonnxruntime missing");
                    }

                    @Override
                    public String transcribe(float[] samples) {
                        return "";
                    }
                };
        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, crashingEngine, baseConfig(8), listener,
                new GigaAmStreamingSession.ReleaseGate(), null);
        session.start();
        assertTrue(listener.awaitFailed());
        assertEquals(
                Collections.singletonList(GigaAmStreamingSession.FailureReason.ENGINE_ERROR),
                listener.failures);
        assertEquals(1, capture.focusClosedCount.get());
        assertEquals(1, capture.sessionClosedCount.get());
    }

    @Test
    public void cancelWakesWaiterBlockedOnReleaseGateWithoutOpeningCapture() throws Exception {
        GigaAmStreamingSession.ReleaseGate gate = new GigaAmStreamingSession.ReleaseGate();
        final CountDownLatch firstOpened = new CountDownLatch(1);
        final CountDownLatch allowFirstClose = new CountDownLatch(1);
        final AtomicBoolean secondOpened = new AtomicBoolean(false);

        FakeCapturePort firstCapture = new FakeCapturePort(null, null, true) {
            @Override
            void onOpen() {
                firstOpened.countDown();
            }

            @Override
            void onBeforeClose() {
                try {
                    allowFirstClose.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        FakeCapturePort secondCapture = new FakeCapturePort(null, null, true) {
            @Override
            void onOpen() {
                secondOpened.set(true);
            }
        };

        RecordingListener listener1 = new RecordingListener();
        RecordingListener listener2 = new RecordingListener();
        GigaAmStreamingSession session1 = new GigaAmStreamingSession(
                firstCapture, noopEngine(), baseConfig(8), listener1, gate, null);
        GigaAmStreamingSession session2 = new GigaAmStreamingSession(
                secondCapture, noopEngine(), baseConfig(8), listener2, gate, null);

        session1.start();
        assertTrue(firstOpened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        session2.start();
        Thread.sleep(50L);
        session2.cancel();
        assertTrue(session2.isCancelled());
        assertFalse(secondOpened.get());
        assertEquals(0, secondCapture.focusClosedCount.get());

        session1.stop();
        allowFirstClose.countDown();
        assertTrue(listener1.awaitCompleted());
        assertFalse("Cancelled session must not open capture after gate opens", secondOpened.get());
    }

    @Test
    public void errorInProducerEmitsCaptureFailureAndReleasesGate() throws Exception {
        GigaAmStreamingSession.ReleaseGate gate = new GigaAmStreamingSession.ReleaseGate();
        FakeCapturePort crashingCapture = new FakeCapturePort(null, null, false) {
            @Override
            public int nextRead(short[] dest, int offset, int size) {
                throw new AssertionError("native read error");
            }
        };
        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                crashingCapture, noopEngine(), baseConfig(8), listener, gate, null);
        session.start();
        assertTrue(listener.awaitFailed());
        assertEquals(
                Collections.singletonList(GigaAmStreamingSession.FailureReason.CAPTURE_READ_FAILED),
                listener.failures);
        assertEquals(1, crashingCapture.focusClosedCount.get());
        assertEquals(1, crashingCapture.sessionClosedCount.get());
    }

    @Test
    public void audioLevelSilentPcmProducesZero() throws Exception {
        short[] audio = new short[FRAME_SIZE * 5];
        final AtomicInteger chunkIdx = new AtomicInteger(0);
        FakeCapturePort capture = new FakeCapturePort(audio, new int[] {
                FRAME_SIZE, FRAME_SIZE, FRAME_SIZE, FRAME_SIZE, FRAME_SIZE
        }, false) {
            @Override
            int nextRead(short[] dest, int offset, int size) throws CaptureException {
                if (chunkIdx.getAndIncrement() > 0) {
                    try {
                        Thread.sleep(20L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }
                return super.nextRead(dest, offset, size);
            }
        };

        final List<Float> levels = new CopyOnWriteArrayList<>();
        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture,
                noopEngine(),
                baseConfig(16),
                listener,
                new GigaAmStreamingSession.AudioLevelListener() {
                    @Override
                    public void onAudioLevel(float level01) {
                        levels.add(level01);
                    }
                });
        session.start();
        assertTrue(listener.awaitCompleted());

        assertFalse("Expected at least one audio level emission", levels.isEmpty());
        for (float level : levels) {
            assertEquals("Expected silent PCM level to be 0f", 0f, level, 0f);
        }
    }

    @Test
    public void audioLevelLoudThenSilentRisesAndDecaysSmoothly() throws Exception {
        final int loudFrames = 8;
        final int silentFrames = 16;
        final int totalFrames = loudFrames + silentFrames;
        final AtomicInteger chunkIdx = new AtomicInteger(0);
        FakeCapturePort capture = new FakeCapturePort(null, null, false) {
            @Override
            int nextRead(short[] dest, int offset, int size) {
                int idx = chunkIdx.getAndIncrement();
                if (idx >= totalFrames) {
                    return -1;
                }
                if (idx > 0) {
                    try {
                        Thread.sleep(20L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }
                int count = Math.min(size, FRAME_SIZE);
                short amplitude = idx < loudFrames ? (short) 16384 : (short) 0;
                Arrays.fill(dest, offset, offset + count, amplitude);
                return count;
            }
        };

        final List<Float> levels = new CopyOnWriteArrayList<>();
        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture,
                noopEngine(),
                baseConfig(32),
                listener,
                new GigaAmStreamingSession.AudioLevelListener() {
                    @Override
                    public void onAudioLevel(float level01) {
                        levels.add(level01);
                    }
                });
        session.start();
        assertTrue(listener.awaitCompleted());

        assertEquals(totalFrames, levels.size());
        float peakLoud = levels.get(loudFrames - 1);
        assertTrue("Expected loud smoothed level > 0.6f, got " + peakLoud, peakLoud > 0.6f);
        assertTrue("Expected first silent frame to decay smoothly rather than snap to 0f",
                levels.get(loudFrames) > 0f && levels.get(loudFrames) < peakLoud);
        for (int i = loudFrames + 1; i < levels.size(); i++) {
            float prev = levels.get(i - 1);
            float curr = levels.get(i);
            assertTrue("Expected monotonic decay at index " + i + ": " + prev + " -> " + curr,
                    curr <= prev);
        }
        float finalLevel = levels.get(levels.size() - 1);
        assertTrue("Expected decayed tail level < 0.2f, got " + finalLevel, finalLevel < 0.2f);
    }

    @Test
    public void audioLevelSuppressedAfterCancel() throws Exception {
        final CountDownLatch firstLevelLatch = new CountDownLatch(1);
        final CountDownLatch cancelIssuedLatch = new CountDownLatch(1);
        final AtomicBoolean cancelIssued = new AtomicBoolean(false);
        final AtomicInteger postCancelEmissions = new AtomicInteger(0);
        final AtomicInteger chunkIdx = new AtomicInteger(0);

        FakeCapturePort capture = new FakeCapturePort(null, null, false) {
            @Override
            int nextRead(short[] dest, int offset, int size) {
                int idx = chunkIdx.getAndIncrement();
                if (idx == 0) {
                    int count = Math.min(size, FRAME_SIZE);
                    Arrays.fill(dest, offset, offset + count, (short) 16384);
                    return count;
                }
                if (idx == 1) {
                    try {
                        cancelIssuedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                        Thread.sleep(20L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                    int count = Math.min(size, FRAME_SIZE);
                    Arrays.fill(dest, offset, offset + count, (short) 16384);
                    return count;
                }
                return -1;
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture,
                noopEngine(),
                baseConfig(16),
                listener,
                new GigaAmStreamingSession.AudioLevelListener() {
                    @Override
                    public void onAudioLevel(float level01) {
                        if (cancelIssued.get()) {
                            postCancelEmissions.incrementAndGet();
                        }
                        firstLevelLatch.countDown();
                    }
                });
        session.start();
        assertTrue(firstLevelLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        cancelIssued.set(true);
        session.cancel();
        cancelIssuedLatch.countDown();
        assertTrue(capture.awaitClosed());
        assertEquals(0, postCancelEmissions.get());
    }

    @Test
    public void audioLevelSuppressedAfterStop() throws Exception {
        final CountDownLatch firstLevelLatch = new CountDownLatch(1);
        final CountDownLatch stopIssuedLatch = new CountDownLatch(1);
        final AtomicBoolean stopIssued = new AtomicBoolean(false);
        final AtomicInteger postStopEmissions = new AtomicInteger(0);
        final AtomicInteger chunkIdx = new AtomicInteger(0);

        FakeCapturePort capture = new FakeCapturePort(null, null, false) {
            @Override
            int nextRead(short[] dest, int offset, int size) {
                int idx = chunkIdx.getAndIncrement();
                if (idx == 0) {
                    int count = Math.min(size, FRAME_SIZE);
                    Arrays.fill(dest, offset, offset + count, (short) 16384);
                    return count;
                }
                if (idx == 1) {
                    try {
                        stopIssuedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                        Thread.sleep(20L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                    int count = Math.min(size, FRAME_SIZE);
                    Arrays.fill(dest, offset, offset + count, (short) 16384);
                    return count;
                }
                return -1;
            }
        };

        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture,
                noopEngine(),
                baseConfig(16),
                listener,
                new GigaAmStreamingSession.AudioLevelListener() {
                    @Override
                    public void onAudioLevel(float level01) {
                        if (stopIssued.get()) {
                            postStopEmissions.incrementAndGet();
                        }
                        firstLevelLatch.countDown();
                    }
                });
        session.start();
        assertTrue(firstLevelLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        stopIssued.set(true);
        session.stop();
        stopIssuedLatch.countDown();
        assertTrue(listener.awaitCompleted());
        assertEquals(0, postStopEmissions.get());
    }

    @Test
    public void fourArgConstructorStillWorksIdentically() throws Exception {
        short[] audio = new short[FRAME_SIZE * 4];
        Arrays.fill(audio, (short) 4000);
        FakeCapturePort capture = new FakeCapturePort(audio, new int[] {FRAME_SIZE}, false);
        GigaAmStreamingSession.EngineBridge engine = new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) {
                return 0.9f;
            }

            @Override
            public String transcribe(float[] samples) {
                return "hello";
            }
        };
        RecordingListener listener = new RecordingListener();
        GigaAmStreamingSession session = new GigaAmStreamingSession(
                capture, engine, baseConfig(8), listener);
        assertTrue(session.start());
        assertTrue(listener.awaitCompleted());
        assertEquals(Collections.singletonList("hello"), listener.commits);
        assertTrue(listener.failures.isEmpty());
    }

    private static StreamingConfig baseConfig(int maxQueuedChunks) {
        return StreamingConfig.builder()
                .sampleRate(SAMPLE_RATE)
                .vadFrameSize(FRAME_SIZE)
                .preRollMs(0)
                .silenceFinalMs(64)
                .maxWindowMs(2_000)
                .overlapMs(0)
                .draftIntervalMs(32)
                .minSpeechFrames(2)
                .maxSessionDurationMs(300_000L)
                .maxQueuedChunks(maxQueuedChunks)
                .build();
    }

    private static GigaAmStreamingSession.EngineBridge noopEngine() {
        return new GigaAmStreamingSession.EngineBridge() {
            @Override
            public float evaluateVad(float[] frame512, boolean resetFirst) {
                return 0.0f;
            }

            @Override
            public String transcribe(float[] samples) {
                return "";
            }
        };
    }

    private static void assertAllZero(float[] values) {
        assertTrue("Expected zeroed float buffer", isAllZero(values));
    }

    private static boolean isAllZero(float[] values) {
        if (values == null) {
            return false;
        }
        for (float v : values) {
            if (v != 0f) {
                return false;
            }
        }
        return true;
    }

    private static void assertAllZero(short[] values) {
        for (short v : values) {
            assertEquals("Expected zeroed short buffer", 0, v);
        }
    }

    private static final class RecordingListener implements GigaAmStreamingSession.SessionListener {
        final List<String> drafts = new CopyOnWriteArrayList<>();
        final List<String> commits = new CopyOnWriteArrayList<>();
        final List<GigaAmStreamingSession.FailureReason> failures = new CopyOnWriteArrayList<>();
        final AtomicInteger completedCount = new AtomicInteger(0);
        private final CountDownLatch completedLatch = new CountDownLatch(1);
        private final CountDownLatch failedLatch = new CountDownLatch(1);

        @Override
        public void onDraftUpdated(String draft) {
            drafts.add(draft);
        }

        @Override
        public void onPhraseCommitted(String phrase) {
            commits.add(phrase);
        }

        @Override
        public void onCompleted() {
            completedCount.incrementAndGet();
            completedLatch.countDown();
        }

        @Override
        public void onFailed(GigaAmStreamingSession.FailureReason reason) {
            failures.add(reason);
            failedLatch.countDown();
        }

        boolean awaitCompleted() throws InterruptedException {
            return completedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        boolean awaitFailed() throws InterruptedException {
            return failedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static class FakeCapturePort implements GigaAmAudioCapturePort {
        final AtomicInteger focusClosedCount = new AtomicInteger(0);
        final AtomicInteger sessionClosedCount = new AtomicInteger(0);
        final List<short[]> seenReadBuffers = new CopyOnWriteArrayList<>();

        private final short[] samples;
        private final Queue<Integer> chunkSizes = new ArrayDeque<>();
        private final boolean blockAfterSamples;
        private final CaptureException.Reason openFailure;
        private final CountDownLatch allChunksRead = new CountDownLatch(1);
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private int cursor;

        FakeCapturePort(short[] samples, int[] sizes, boolean blockAfterSamples) {
            this(samples, sizes, blockAfterSamples, null);
        }

        private FakeCapturePort(
                short[] samples,
                int[] sizes,
                boolean blockAfterSamples,
                CaptureException.Reason openFailure) {
            this.samples = samples;
            if (sizes != null) {
                for (int s : sizes) {
                    chunkSizes.add(s);
                }
            }
            this.blockAfterSamples = blockAfterSamples;
            this.openFailure = openFailure;
        }

        static FakeCapturePort failingOpen(CaptureException.Reason reason) {
            return new FakeCapturePort(null, null, false, reason);
        }

        void onOpen() {
        }

        void onBeforeClose() {
        }

        int nextRead(short[] dest, int offset, int size) throws CaptureException {
            if (samples == null) {
                return -1;
            }
            if (cursor >= samples.length) {
                allChunksRead.countDown();
                return blockAfterSamples ? 0 : -1;
            }
            int requested = chunkSizes.isEmpty() ? size : chunkSizes.remove();
            int count = Math.min(Math.min(size, requested), samples.length - cursor);
            System.arraycopy(samples, cursor, dest, offset, count);
            cursor += count;
            if (cursor >= samples.length) {
                allChunksRead.countDown();
            }
            return count;
        }

        boolean awaitAllChunksRead() throws InterruptedException {
            return allChunksRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        boolean awaitClosed() throws InterruptedException {
            return closedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        @Override
        public FocusHandle requestExclusiveFocus() {
            return new FocusHandle() {
                @Override
                public void close() {
                    focusClosedCount.incrementAndGet();
                }
            };
        }

        @Override
        public Session openSession(int sampleRate) throws CaptureException {
            onOpen();
            if (openFailure != null) {
                throw new CaptureException(openFailure, "open failed: " + openFailure);
            }
            final Object stopLock = new Object();
            final AtomicBoolean stopped = new AtomicBoolean(false);
            return new Session() {
                @Override
                public int read(short[] destination, int offsetInShorts, int sizeInShorts)
                        throws CaptureException {
                    seenReadBuffers.add(destination);
                    while (true) {
                        synchronized (stopLock) {
                            if (stopped.get()) {
                                return -1;
                            }
                        }
                        int result = nextRead(destination, offsetInShorts, sizeInShorts);
                        if (result == 0 && blockAfterSamples) {
                            synchronized (stopLock) {
                                if (!stopped.get()) {
                                    try {
                                        stopLock.wait(50L);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        return -1;
                                    }
                                }
                            }
                            continue;
                        }
                        return result;
                    }
                }

                @Override
                public void stop() {
                    synchronized (stopLock) {
                        stopped.set(true);
                        stopLock.notifyAll();
                    }
                }

                @Override
                public void close() {
                    onBeforeClose();
                    sessionClosedCount.incrementAndGet();
                    closedLatch.countDown();
                }
            };
        }
    }
}
