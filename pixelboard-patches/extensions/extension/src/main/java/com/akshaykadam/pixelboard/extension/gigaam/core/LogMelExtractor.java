package com.akshaykadam.pixelboard.extension.gigaam.core;

/**
 * Thread-safe GigaAM Log-Mel feature extractor:
 * 16 kHz mono PCM, 64 HTK mel bins, 20 ms window ({@code winLength = nFft = 320}),
 * 10 ms hop ({@code hopLength = 160}), {@code center = false}, periodic Hann window,
 * power spectrum {@code Re^2 + Im^2}, and {@code ln(clamp(melEnergy, 1e-9, 1e9))}.
 *
 * <p>Outputs channel-major {@code [64, T]} data ready for ONNX tensor shape {@code [1, 64, T]}.
 */
public final class LogMelExtractor {
    public static final int N_MELS = MelFilterBank.N_MELS;
    public static final int WIN_LENGTH = MelFilterBank.WIN_LENGTH;
    public static final int HOP_LENGTH = MelFilterBank.HOP_LENGTH;

    private static final double[] WINDOW = MelFilterBank.hannWindow(WIN_LENGTH);
    private static final MelFilterBank FILTER_BANK = new MelFilterBank(
            MelFilterBank.SAMPLE_RATE,
            N_MELS,
            MelFilterBank.N_FFT,
            0.0,
            MelFilterBank.SAMPLE_RATE / 2.0
    );

    /** Returns the number of frames produced by {@link #extract(float[])} for {@code sampleCount} samples. */
    public int frameCount(int sampleCount) {
        return MelFilterBank.frameCount(sampleCount, MelFilterBank.N_FFT, HOP_LENGTH);
    }

    /**
     * Extracts flat channel-major {@code [64, T]} Log-Mel features from 16 kHz mono PCM samples.
     * Returns an empty feature object when fewer than 320 samples are provided.
     */
    public LogMelFeatures extract(float[] pcm16k) {
        if (pcm16k == null) {
            throw new IllegalArgumentException("pcm16k must not be null");
        }
        int frames = frameCount(pcm16k.length);
        if (frames == 0) {
            return new LogMelFeatures(new float[0], N_MELS, 0);
        }

        FrameScratch scratch = new FrameScratch();
        float[] data = new float[N_MELS * frames];
        double[][] filterWeights = FILTER_BANK.getWeights();
        for (int frame = 0; frame < frames; frame++) {
            extractFrame(pcm16k, frame * HOP_LENGTH, frame, frames, data, filterWeights, scratch);
        }
        return new LogMelFeatures(data, N_MELS, frames);
    }

    private static void extractFrame(
            float[] pcm16k,
            int offset,
            int frameIndex,
            int numFrames,
            float[] data,
            double[][] filterWeights,
            FrameScratch scratch
    ) {
        for (int i = 0; i < WIN_LENGTH; i++) {
            scratch.windowed[i] = pcm16k[offset + i] * WINDOW[i];
        }
        RealFft320.computePowerSpectrumInto(
                scratch.windowed,
                scratch.power,
                scratch.workReal,
                scratch.workImag
        );
        for (int mel = 0; mel < N_MELS; mel++) {
            data[mel * numFrames + frameIndex] =
                    MelFilterBank.scale(dotProduct(scratch.power, filterWeights[mel]));
        }
    }

    private static double dotProduct(double[] power, double[] weights) {
        double sum = 0.0;
        for (int bin = 0; bin < MelFilterBank.SPECTRUM_BINS; bin++) {
            sum += power[bin] * weights[bin];
        }
        return sum;
    }

    private static final class FrameScratch {
        private final double[] windowed = new double[WIN_LENGTH];
        private final double[] power = new double[MelFilterBank.SPECTRUM_BINS];
        private final double[] workReal = new double[RealFft320.SIZE];
        private final double[] workImag = new double[RealFft320.SIZE];
    }

    /**
     * Flat channel-major {@code [nMels, numFrames]} Log-Mel feature container
     * ready to wrap directly as an ONNX tensor of shape {@code [1, nMels, numFrames]}.
     */
    public static final class LogMelFeatures {
        private final float[] data;
        private final int nMels;
        private final int numFrames;

        public LogMelFeatures(float[] data, int nMels, int numFrames) {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            if (nMels <= 0) {
                throw new IllegalArgumentException("nMels must be positive, got " + nMels);
            }
            if (numFrames < 0) {
                throw new IllegalArgumentException("numFrames must be non-negative, got " + numFrames);
            }
            long expectedSize = (long) nMels * numFrames;
            if (expectedSize != data.length) {
                throw new IllegalArgumentException(
                        "Expected data length " + expectedSize + " for [" + nMels + ", " + numFrames
                                + "], got " + data.length
                );
            }
            this.data = data;
            this.nMels = nMels;
            this.numFrames = numFrames;
        }

        public float[] getData() {
            return data;
        }

        public int getNMels() {
            return nMels;
        }

        public int getNumFrames() {
            return numFrames;
        }

        public boolean isEmpty() {
            return numFrames == 0;
        }

        public float at(int mel, int frame) {
            return data[mel * numFrames + frame];
        }

        @Override
        public String toString() {
            return "LogMelFeatures(nMels=" + nMels + ", numFrames=" + numFrames + ")";
        }
    }
}
