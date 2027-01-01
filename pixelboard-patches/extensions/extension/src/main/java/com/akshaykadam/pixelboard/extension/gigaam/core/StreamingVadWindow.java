package com.akshaykadam.pixelboard.extension.gigaam.core;

import java.util.Arrays;

/**
 * Stateful VAD-driven sliding window for streaming ASR using primitive {@code float[]} buffers.
 *
 * <p>Implements hysteresis thresholds, pre-roll ring buffering, short-spike filtering,
 * silence-tail commit preservation across max-window splits, overlap retention,
 * adaptive lag-based draft throttling, and explicit zeroing of PCM memory in {@link #clear()}.
 */
public final class StreamingVadWindow {
    private static final long LAG_MEDIUM_MS = 1_000L;
    private static final long LAG_HIGH_MS = 3_000L;
    private static final long LAG_SKIP_MS = 6_000L;
    private static final long DRAFT_MULTIPLIER_NORMAL = 1L;
    private static final long DRAFT_MULTIPLIER_MEDIUM = 2L;
    private static final long DRAFT_MULTIPLIER_HIGH = 4L;

    private final StreamingConfig config;
    private final float[] preRoll;
    private final float[] speechBuffer;
    private int preRollWriteIndex;
    private int preRollSize;
    private int speechSize;
    private boolean windowActive;
    private boolean inSpeech;
    private int speechFrameCount;
    private int silenceTailSamples;
    private int samplesSinceLastDraft;

    public StreamingVadWindow() {
        this(new StreamingConfig());
    }

    public StreamingVadWindow(StreamingConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        this.config = config;
        int maxPreRollSamples;
        if (config.getMinSpeechFrames() <= 1) {
            maxPreRollSamples = config.getMaxWindowSamples();
        } else {
            long available = (long) config.getMaxWindowSamples()
                    - (long) (config.getMinSpeechFrames() - 1) * (long) config.getVadFrameSize()
                    - 1L;
            maxPreRollSamples = (int) Math.max(0L, available);
        }
        this.preRoll = new float[Math.min(config.getPreRollSamples(), maxPreRollSamples)];
        this.speechBuffer = new float[config.getMaxWindowSamples() + config.getVadFrameSize()];
    }

    public WindowAction processFrame(float[] frame, float speechProbability) {
        return processFrame(frame, speechProbability, 0L);
    }

    public WindowAction processFrame(float[] frame, float speechProbability, long lagMs) {
        if (frame == null || frame.length != config.getVadFrameSize()) {
            int actual = frame == null ? -1 : frame.length;
            throw new IllegalArgumentException(
                    "Expected frame of size " + config.getVadFrameSize() + ", got " + actual
            );
        }
        float probability = Float.isFinite(speechProbability) ? speechProbability : 0f;
        inSpeech = inSpeech
                ? probability >= config.getVadEndThreshold()
                : probability >= config.getVadStartThreshold();
        if (!windowActive && !inSpeech) {
            appendPreRoll(frame);
            return WindowAction.None.INSTANCE;
        }
        if (!windowActive) {
            activateWindow(frame);
        } else {
            System.arraycopy(frame, 0, speechBuffer, speechSize, frame.length);
            speechSize += frame.length;
            if (inSpeech) {
                speechFrameCount += 1;
                silenceTailSamples = 0;
            } else {
                silenceTailSamples += frame.length;
            }
            samplesSinceLastDraft += frame.length;
        }
        return evaluateWindowAction(lagMs);
    }

    public float[] finish() {
        float[] snapshot = null;
        if (windowActive && speechFrameCount >= config.getMinSpeechFrames() && speechSize > 0) {
            snapshot = Arrays.copyOf(speechBuffer, speechSize);
        }
        clear();
        return snapshot;
    }

    /** Zeroes all internal PCM buffers and resets window state. */
    public void clear() {
        Arrays.fill(preRoll, 0f);
        preRollWriteIndex = 0;
        preRollSize = 0;
        Arrays.fill(speechBuffer, 0f);
        speechSize = 0;
        windowActive = false;
        inSpeech = false;
        speechFrameCount = 0;
        silenceTailSamples = 0;
        samplesSinceLastDraft = 0;
    }

    boolean areInternalBuffersZeroed() {
        for (float sample : preRoll) {
            if (sample != 0f) {
                return false;
            }
        }
        for (float sample : speechBuffer) {
            if (sample != 0f) {
                return false;
            }
        }
        return true;
    }

    private void appendPreRoll(float[] frame) {
        if (preRoll.length == 0) {
            return;
        }
        if (frame.length >= preRoll.length) {
            int startIndex = frame.length - preRoll.length;
            System.arraycopy(frame, startIndex, preRoll, 0, preRoll.length);
            preRollWriteIndex = 0;
            preRollSize = preRoll.length;
            return;
        }
        int firstChunk = Math.min(frame.length, preRoll.length - preRollWriteIndex);
        System.arraycopy(frame, 0, preRoll, preRollWriteIndex, firstChunk);
        int remaining = frame.length - firstChunk;
        if (remaining > 0) {
            System.arraycopy(frame, firstChunk, preRoll, 0, remaining);
        }
        preRollWriteIndex = (preRollWriteIndex + frame.length) % preRoll.length;
        preRollSize = Math.min(preRollSize + frame.length, preRoll.length);
    }

    private void activateWindow(float[] frame) {
        if (preRollSize > 0) {
            int start = preRollSize < preRoll.length ? 0 : preRollWriteIndex;
            int firstLen = Math.min(preRollSize, preRoll.length - start);
            System.arraycopy(preRoll, start, speechBuffer, 0, firstLen);
            int secondLen = preRollSize - firstLen;
            if (secondLen > 0) {
                System.arraycopy(preRoll, 0, speechBuffer, firstLen, secondLen);
            }
            speechSize = preRollSize;
            Arrays.fill(preRoll, 0f);
            preRollWriteIndex = 0;
            preRollSize = 0;
        } else {
            speechSize = 0;
        }
        System.arraycopy(frame, 0, speechBuffer, speechSize, frame.length);
        speechSize += frame.length;
        windowActive = true;
        speechFrameCount = 1;
        silenceTailSamples = 0;
        samplesSinceLastDraft = frame.length;
    }

    private WindowAction evaluateWindowAction(long lagMs) {
        if (silenceTailSamples >= config.getSilenceFinalSamples()) {
            return commitWindow(false);
        }
        if (speechSize >= config.getMaxWindowSamples()) {
            return commitWindow(true);
        }
        if (speechFrameCount >= config.getMinSpeechFrames()) {
            return maybeEvaluateDraft(lagMs);
        }
        return WindowAction.None.INSTANCE;
    }

    private WindowAction commitWindow(boolean keepOverlap) {
        boolean isValidSpeech = speechFrameCount >= config.getMinSpeechFrames() && speechSize > 0;
        boolean retainOverlap = keepOverlap && isValidSpeech;
        WindowAction action = isValidSpeech
                ? new WindowAction.CommitPhrase(Arrays.copyOf(speechBuffer, speechSize), keepOverlap)
                : WindowAction.None.INSTANCE;
        int prevSize = speechSize;
        int overlapLen = retainOverlap ? Math.min(config.getOverlapSamples(), prevSize) : 0;
        if (overlapLen > 0) {
            System.arraycopy(speechBuffer, prevSize - overlapLen, speechBuffer, 0, overlapLen);
        }
        Arrays.fill(speechBuffer, overlapLen, prevSize, 0f);
        speechSize = overlapLen;
        windowActive = retainOverlap;
        inSpeech = retainOverlap && inSpeech;
        speechFrameCount = 0;
        silenceTailSamples = (retainOverlap && !inSpeech) ? silenceTailSamples : 0;
        samplesSinceLastDraft = 0;
        return action;
    }

    private WindowAction maybeEvaluateDraft(long lagMs) {
        if (lagMs > LAG_SKIP_MS) {
            return WindowAction.None.INSTANCE;
        }
        long multiplier;
        if (lagMs > LAG_HIGH_MS) {
            multiplier = DRAFT_MULTIPLIER_HIGH;
        } else if (lagMs > LAG_MEDIUM_MS) {
            multiplier = DRAFT_MULTIPLIER_MEDIUM;
        } else {
            multiplier = DRAFT_MULTIPLIER_NORMAL;
        }
        long effectiveInterval = (long) config.getDraftIntervalSamples() * multiplier;
        if ((long) samplesSinceLastDraft >= effectiveInterval) {
            samplesSinceLastDraft = 0;
            return new WindowAction.EvaluateDraft(Arrays.copyOf(speechBuffer, speechSize));
        }
        return WindowAction.None.INSTANCE;
    }

    @Override
    public String toString() {
        return "StreamingVadWindow(windowActive=" + windowActive
                + ", speechSize=" + speechSize
                + ", preRollSize=" + preRollSize + ")";
    }

    /** Action emitted by {@link StreamingVadWindow#processFrame(float[], float, long)}. */
    public abstract static class WindowAction {
        private WindowAction() {
        }

        public static final class None extends WindowAction {
            public static final None INSTANCE = new None();

            private None() {
            }

            @Override
            public String toString() {
                return "None";
            }
        }

        public static final class EvaluateDraft extends WindowAction {
            private final float[] samples;

            public EvaluateDraft(float[] samples) {
                if (samples == null) {
                    throw new IllegalArgumentException("samples must not be null");
                }
                this.samples = samples;
            }

            public float[] getSamples() {
                return samples;
            }

            @Override
            public String toString() {
                return "EvaluateDraft(samples=" + samples.length + ")";
            }
        }

        public static final class CommitPhrase extends WindowAction {
            private final float[] samples;
            private final boolean keepOverlap;

            public CommitPhrase(float[] samples, boolean keepOverlap) {
                if (samples == null) {
                    throw new IllegalArgumentException("samples must not be null");
                }
                this.samples = samples;
                this.keepOverlap = keepOverlap;
            }

            public float[] getSamples() {
                return samples;
            }

            public boolean isKeepOverlap() {
                return keepOverlap;
            }

            @Override
            public String toString() {
                return "CommitPhrase(samples=" + samples.length + ", keepOverlap=" + keepOverlap + ")";
            }
        }
    }
}
