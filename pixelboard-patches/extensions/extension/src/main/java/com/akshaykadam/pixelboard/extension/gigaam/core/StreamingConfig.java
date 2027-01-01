package com.akshaykadam.pixelboard.extension.gigaam.core;

import java.util.Objects;

/**
 * Validated immutable configuration for streaming VAD windowing and dictation limits.
 */
public final class StreamingConfig {
    public static final int SAMPLE_RATE = 16_000;
    public static final int VAD_FRAME_SIZE = 512;
    public static final float DEFAULT_VAD_START_THRESHOLD = 0.5f;
    public static final float DEFAULT_VAD_END_THRESHOLD = 0.35f;
    public static final int DEFAULT_PRE_ROLL_MS = 300;
    public static final int DEFAULT_SILENCE_FINAL_MS = 700;
    public static final int DEFAULT_MAX_WINDOW_MS = 12_000;
    public static final int DEFAULT_OVERLAP_MS = 400;
    public static final int DEFAULT_DRAFT_INTERVAL_MS = 600;
    public static final int DEFAULT_MIN_SPEECH_FRAMES = 3;
    public static final long DEFAULT_MAX_SESSION_DURATION_MS = 300_000L;
    public static final int DEFAULT_MAX_QUEUED_CHUNKS = 128;

    private static final long MILLIS_PER_SECOND = 1_000L;

    private final int sampleRate;
    private final int vadFrameSize;
    private final float vadStartThreshold;
    private final float vadEndThreshold;
    private final int preRollMs;
    private final int silenceFinalMs;
    private final int maxWindowMs;
    private final int overlapMs;
    private final int draftIntervalMs;
    private final int minSpeechFrames;
    private final long maxSessionDurationMs;
    private final int maxQueuedChunks;

    private final int preRollSamples;
    private final int silenceFinalSamples;
    private final int maxWindowSamples;
    private final int overlapSamples;
    private final int draftIntervalSamples;
    private final long maxSessionSamples;

    public StreamingConfig() {
        this(
                SAMPLE_RATE,
                VAD_FRAME_SIZE,
                DEFAULT_VAD_START_THRESHOLD,
                DEFAULT_VAD_END_THRESHOLD,
                DEFAULT_PRE_ROLL_MS,
                DEFAULT_SILENCE_FINAL_MS,
                DEFAULT_MAX_WINDOW_MS,
                DEFAULT_OVERLAP_MS,
                DEFAULT_DRAFT_INTERVAL_MS,
                DEFAULT_MIN_SPEECH_FRAMES,
                DEFAULT_MAX_SESSION_DURATION_MS,
                DEFAULT_MAX_QUEUED_CHUNKS
        );
    }

    public StreamingConfig(
            int sampleRate,
            int vadFrameSize,
            float vadStartThreshold,
            float vadEndThreshold,
            int preRollMs,
            int silenceFinalMs,
            int maxWindowMs,
            int overlapMs,
            int draftIntervalMs,
            int minSpeechFrames,
            long maxSessionDurationMs,
            int maxQueuedChunks
    ) {
        validateAudioFormat(sampleRate, vadFrameSize);
        validateVadThresholds(vadStartThreshold, vadEndThreshold);
        validateDurations(preRollMs, silenceFinalMs, maxWindowMs, overlapMs, draftIntervalMs);
        validateLimits(minSpeechFrames, maxSessionDurationMs, maxQueuedChunks);

        this.sampleRate = sampleRate;
        this.vadFrameSize = vadFrameSize;
        this.vadStartThreshold = vadStartThreshold;
        this.vadEndThreshold = vadEndThreshold;
        this.preRollMs = preRollMs;
        this.silenceFinalMs = silenceFinalMs;
        this.maxWindowMs = maxWindowMs;
        this.overlapMs = overlapMs;
        this.draftIntervalMs = draftIntervalMs;
        this.minSpeechFrames = minSpeechFrames;
        this.maxSessionDurationMs = maxSessionDurationMs;
        this.maxQueuedChunks = maxQueuedChunks;

        this.preRollSamples = msToSamples(preRollMs, sampleRate, "preRollMs");
        this.silenceFinalSamples = msToSamples(silenceFinalMs, sampleRate, "silenceFinalMs");
        this.maxWindowSamples = msToSamples(maxWindowMs, sampleRate, "maxWindowMs");
        this.overlapSamples = msToSamples(overlapMs, sampleRate, "overlapMs");
        this.draftIntervalSamples = msToSamples(draftIntervalMs, sampleRate, "draftIntervalMs");
        this.maxSessionSamples = computeMaxSessionSamples(maxSessionDurationMs, sampleRate);

        validateDerivedSamples();
    }

    public static Builder builder() {
        return new Builder();
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getVadFrameSize() {
        return vadFrameSize;
    }

    public float getVadStartThreshold() {
        return vadStartThreshold;
    }

    public float getVadEndThreshold() {
        return vadEndThreshold;
    }

    public int getPreRollMs() {
        return preRollMs;
    }

    public int getSilenceFinalMs() {
        return silenceFinalMs;
    }

    public int getMaxWindowMs() {
        return maxWindowMs;
    }

    public int getOverlapMs() {
        return overlapMs;
    }

    public int getDraftIntervalMs() {
        return draftIntervalMs;
    }

    public int getMinSpeechFrames() {
        return minSpeechFrames;
    }

    public long getMaxSessionDurationMs() {
        return maxSessionDurationMs;
    }

    public int getMaxQueuedChunks() {
        return maxQueuedChunks;
    }

    public int getPreRollSamples() {
        return preRollSamples;
    }

    public int getSilenceFinalSamples() {
        return silenceFinalSamples;
    }

    public int getMaxWindowSamples() {
        return maxWindowSamples;
    }

    public int getOverlapSamples() {
        return overlapSamples;
    }

    public int getDraftIntervalSamples() {
        return draftIntervalSamples;
    }

    public long getMaxSessionSamples() {
        return maxSessionSamples;
    }

    private static void validateAudioFormat(int sampleRate, int vadFrameSize) {
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive: " + sampleRate);
        }
        if (vadFrameSize <= 0) {
            throw new IllegalArgumentException("vadFrameSize must be positive: " + vadFrameSize);
        }
    }

    private static void validateVadThresholds(float vadStartThreshold, float vadEndThreshold) {
        if (!Float.isFinite(vadEndThreshold) || vadEndThreshold <= 0f) {
            throw new IllegalArgumentException(
                    "vadEndThreshold must be finite and > 0: " + vadEndThreshold
            );
        }
        if (!Float.isFinite(vadStartThreshold) || vadStartThreshold > 1f) {
            throw new IllegalArgumentException(
                    "vadStartThreshold must be finite and <= 1: " + vadStartThreshold
            );
        }
        if (vadEndThreshold > vadStartThreshold) {
            throw new IllegalArgumentException(
                    "vadEndThreshold (" + vadEndThreshold
                            + ") must be <= vadStartThreshold (" + vadStartThreshold + ")"
            );
        }
    }

    private static void validateDurations(
            int preRollMs,
            int silenceFinalMs,
            int maxWindowMs,
            int overlapMs,
            int draftIntervalMs
    ) {
        if (preRollMs < 0) {
            throw new IllegalArgumentException("preRollMs must be >= 0: " + preRollMs);
        }
        if (silenceFinalMs <= 0) {
            throw new IllegalArgumentException("silenceFinalMs must be positive: " + silenceFinalMs);
        }
        if (maxWindowMs <= 0) {
            throw new IllegalArgumentException("maxWindowMs must be positive: " + maxWindowMs);
        }
        if (overlapMs < 0 || overlapMs >= maxWindowMs) {
            throw new IllegalArgumentException(
                    "overlapMs (" + overlapMs + ") must be in [0, maxWindowMs=" + maxWindowMs + ")"
            );
        }
        if (draftIntervalMs <= 0) {
            throw new IllegalArgumentException("draftIntervalMs must be positive: " + draftIntervalMs);
        }
    }

    private static void validateLimits(
            int minSpeechFrames,
            long maxSessionDurationMs,
            int maxQueuedChunks
    ) {
        if (minSpeechFrames < 1) {
            throw new IllegalArgumentException("minSpeechFrames must be >= 1: " + minSpeechFrames);
        }
        if (maxSessionDurationMs <= 0L) {
            throw new IllegalArgumentException(
                    "maxSessionDurationMs must be positive: " + maxSessionDurationMs
            );
        }
        if (maxQueuedChunks < 1) {
            throw new IllegalArgumentException("maxQueuedChunks must be >= 1: " + maxQueuedChunks);
        }
    }

    private void validateDerivedSamples() {
        if (silenceFinalSamples <= 0) {
            throw new IllegalArgumentException(
                    "silenceFinalSamples must be positive for silenceFinalMs="
                            + silenceFinalMs + ", sampleRate=" + sampleRate
            );
        }
        if (maxWindowSamples <= 0) {
            throw new IllegalArgumentException(
                    "maxWindowSamples must be positive for maxWindowMs="
                            + maxWindowMs + ", sampleRate=" + sampleRate
            );
        }
        if (overlapSamples >= maxWindowSamples) {
            throw new IllegalArgumentException(
                    "overlapSamples (" + overlapSamples + ") must be < maxWindowSamples ("
                            + maxWindowSamples + ")"
            );
        }
        if (draftIntervalSamples <= 0) {
            throw new IllegalArgumentException(
                    "draftIntervalSamples must be positive for draftIntervalMs="
                            + draftIntervalMs + ", sampleRate=" + sampleRate
            );
        }
        long maxBufferSamples = (long) maxWindowSamples + (long) vadFrameSize;
        if (maxBufferSamples > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "maxWindowSamples (" + maxWindowSamples + ") + vadFrameSize ("
                            + vadFrameSize + ") exceeds Int capacity"
            );
        }
        long minNewWindowSamples = (long) maxWindowSamples - (long) overlapSamples;
        long requiredMinSamples = (long) (minSpeechFrames - 1) * (long) vadFrameSize;
        if (minNewWindowSamples <= requiredMinSamples) {
            throw new IllegalArgumentException(
                    "maxWindowSamples (" + maxWindowSamples + ") - overlapSamples ("
                            + overlapSamples + ") must exceed (minSpeechFrames - 1) * vadFrameSize ("
                            + (minSpeechFrames - 1) + " * " + vadFrameSize + ")"
            );
        }
        if (maxSessionSamples <= 0L) {
            throw new IllegalArgumentException(
                    "maxSessionSamples must be positive for maxSessionDurationMs="
                            + maxSessionDurationMs + ", sampleRate=" + sampleRate
            );
        }
    }

    private static int msToSamples(int durationMs, int sampleRate, String name) {
        long samples = ((long) durationMs * (long) sampleRate) / MILLIS_PER_SECOND;
        if (samples > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    name + " (" + durationMs + " ms) at sampleRate=" + sampleRate
                            + " exceeds Int sample capacity: " + samples
            );
        }
        return (int) samples;
    }

    private static long computeMaxSessionSamples(long maxSessionDurationMs, int sampleRate) {
        long sampleRateLong = sampleRate;
        if (maxSessionDurationMs > Long.MAX_VALUE / sampleRateLong) {
            throw new IllegalArgumentException(
                    "maxSessionDurationMs (" + maxSessionDurationMs + " ms) at sampleRate="
                            + sampleRate + " overflows Long"
            );
        }
        return (maxSessionDurationMs * sampleRateLong) / MILLIS_PER_SECOND;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof StreamingConfig)) {
            return false;
        }
        StreamingConfig that = (StreamingConfig) other;
        return sampleRate == that.sampleRate
                && vadFrameSize == that.vadFrameSize
                && Float.compare(that.vadStartThreshold, vadStartThreshold) == 0
                && Float.compare(that.vadEndThreshold, vadEndThreshold) == 0
                && preRollMs == that.preRollMs
                && silenceFinalMs == that.silenceFinalMs
                && maxWindowMs == that.maxWindowMs
                && overlapMs == that.overlapMs
                && draftIntervalMs == that.draftIntervalMs
                && minSpeechFrames == that.minSpeechFrames
                && maxSessionDurationMs == that.maxSessionDurationMs
                && maxQueuedChunks == that.maxQueuedChunks;
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                sampleRate,
                vadFrameSize,
                vadStartThreshold,
                vadEndThreshold,
                preRollMs,
                silenceFinalMs,
                maxWindowMs,
                overlapMs,
                draftIntervalMs,
                minSpeechFrames,
                maxSessionDurationMs,
                maxQueuedChunks
        );
    }

    @Override
    public String toString() {
        return "StreamingConfig(sampleRate=" + sampleRate
                + ", vadFrameSize=" + vadFrameSize
                + ", vadStartThreshold=" + vadStartThreshold
                + ", vadEndThreshold=" + vadEndThreshold
                + ", preRollMs=" + preRollMs
                + ", silenceFinalMs=" + silenceFinalMs
                + ", maxWindowMs=" + maxWindowMs
                + ", overlapMs=" + overlapMs
                + ", draftIntervalMs=" + draftIntervalMs
                + ", minSpeechFrames=" + minSpeechFrames
                + ", maxSessionDurationMs=" + maxSessionDurationMs
                + ", maxQueuedChunks=" + maxQueuedChunks + ")";
    }

    /** Builder initialized with {@link StreamingConfig} defaults. */
    public static final class Builder {
        private int sampleRate = SAMPLE_RATE;
        private int vadFrameSize = VAD_FRAME_SIZE;
        private float vadStartThreshold = DEFAULT_VAD_START_THRESHOLD;
        private float vadEndThreshold = DEFAULT_VAD_END_THRESHOLD;
        private int preRollMs = DEFAULT_PRE_ROLL_MS;
        private int silenceFinalMs = DEFAULT_SILENCE_FINAL_MS;
        private int maxWindowMs = DEFAULT_MAX_WINDOW_MS;
        private int overlapMs = DEFAULT_OVERLAP_MS;
        private int draftIntervalMs = DEFAULT_DRAFT_INTERVAL_MS;
        private int minSpeechFrames = DEFAULT_MIN_SPEECH_FRAMES;
        private long maxSessionDurationMs = DEFAULT_MAX_SESSION_DURATION_MS;
        private int maxQueuedChunks = DEFAULT_MAX_QUEUED_CHUNKS;

        public Builder sampleRate(int value) {
            this.sampleRate = value;
            return this;
        }

        public Builder vadFrameSize(int value) {
            this.vadFrameSize = value;
            return this;
        }

        public Builder vadStartThreshold(float value) {
            this.vadStartThreshold = value;
            return this;
        }

        public Builder vadEndThreshold(float value) {
            this.vadEndThreshold = value;
            return this;
        }

        public Builder preRollMs(int value) {
            this.preRollMs = value;
            return this;
        }

        public Builder silenceFinalMs(int value) {
            this.silenceFinalMs = value;
            return this;
        }

        public Builder maxWindowMs(int value) {
            this.maxWindowMs = value;
            return this;
        }

        public Builder overlapMs(int value) {
            this.overlapMs = value;
            return this;
        }

        public Builder draftIntervalMs(int value) {
            this.draftIntervalMs = value;
            return this;
        }

        public Builder minSpeechFrames(int value) {
            this.minSpeechFrames = value;
            return this;
        }

        public Builder maxSessionDurationMs(long value) {
            this.maxSessionDurationMs = value;
            return this;
        }

        public Builder maxQueuedChunks(int value) {
            this.maxQueuedChunks = value;
            return this;
        }

        public StreamingConfig build() {
            return new StreamingConfig(
                    sampleRate,
                    vadFrameSize,
                    vadStartThreshold,
                    vadEndThreshold,
                    preRollMs,
                    silenceFinalMs,
                    maxWindowMs,
                    overlapMs,
                    draftIntervalMs,
                    minSpeechFrames,
                    maxSessionDurationMs,
                    maxQueuedChunks
            );
        }
    }
}
