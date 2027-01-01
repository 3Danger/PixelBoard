package com.akshaykadam.pixelboard.extension.gigaam.core;

/**
 * Thread-safe GigaAM Log-Mel feature extractor supporting both:
 * <ul>
 *   <li>{@link GigaAmModelCatalog.PreprocessorKind#V4_UNCENTERED_320}: 16 kHz mono PCM,
 *       64 HTK mel bins, {@code winLength = nFft = 320}, {@code hopLength = 160},
 *       {@code center = false}, periodic Hann window, power spectrum, {@code ln(clamp(e, 1e-9, 1e9))}.</li>
 *   <li>{@link GigaAmModelCatalog.PreprocessorKind#V2_CENTERED_400}: 16 kHz mono PCM,
 *       64 HTK mel bins, {@code winLength = nFft = 400}, {@code hopLength = 160},
 *       reflect-padded by 200 samples on each side, periodic Hann window, power spectrum,
 *       {@code ln(clamp(e, 1e-9, 1e9))}.</li>
 * </ul>
 *
 * <p>Outputs channel-major {@code [64, T]} data ready for ONNX tensor shape {@code [1, 64, T]}.
 */
public final class LogMelExtractor {
    public static final int N_MELS = MelFilterBank.N_MELS;
    public static final int WIN_LENGTH = MelFilterBank.WIN_LENGTH;
    public static final int HOP_LENGTH = MelFilterBank.HOP_LENGTH;

    private static final int V2_N_FFT = 400;
    private static final int V2_PAD = V2_N_FFT / 2;

    private static final double[] WINDOW_320 = MelFilterBank.hannWindow(WIN_LENGTH);
    private static final MelFilterBank FILTER_BANK_320 = new MelFilterBank(
            MelFilterBank.SAMPLE_RATE,
            N_MELS,
            MelFilterBank.N_FFT,
            0.0,
            MelFilterBank.SAMPLE_RATE / 2.0
    );

    private static final double[] WINDOW_400 = MelFilterBank.hannWindow(V2_N_FFT);
    private static final MelFilterBank FILTER_BANK_400 = new MelFilterBank(
            MelFilterBank.SAMPLE_RATE,
            N_MELS,
            V2_N_FFT,
            0.0,
            MelFilterBank.SAMPLE_RATE / 2.0
    );

    private final GigaAmModelCatalog.PreprocessorKind kind;
    private final int nFft;
    private final int spectrumBins;
    private final double[] window;
    private final MelFilterBank filterBank;

    public LogMelExtractor() {
        this(GigaAmModelCatalog.PreprocessorKind.V4_UNCENTERED_320);
    }

    public LogMelExtractor(GigaAmModelCatalog.PreprocessorKind kind) {
        if (kind == null) {
            throw new IllegalArgumentException("PreprocessorKind must not be null");
        }
        this.kind = kind;
        if (kind == GigaAmModelCatalog.PreprocessorKind.V2_CENTERED_400) {
            this.nFft = V2_N_FFT;
            this.spectrumBins = RealFft400.SPECTRUM_BINS;
            this.window = WINDOW_400;
            this.filterBank = FILTER_BANK_400;
        } else {
            this.nFft = MelFilterBank.N_FFT;
            this.spectrumBins = MelFilterBank.SPECTRUM_BINS;
            this.window = WINDOW_320;
            this.filterBank = FILTER_BANK_320;
        }
    }

    public GigaAmModelCatalog.PreprocessorKind getKind() {
        return kind;
    }

    public int minSamples() {
        return kind == GigaAmModelCatalog.PreprocessorKind.V2_CENTERED_400 ? 1 : MelFilterBank.N_FFT;
    }

    /** Returns the number of frames produced by {@link #extract(float[])} for {@code sampleCount} samples. */
    public int frameCount(int sampleCount) {
        if (kind == GigaAmModelCatalog.PreprocessorKind.V2_CENTERED_400) {
            return sampleCount <= 0 ? 0 : sampleCount / HOP_LENGTH + 1;
        }
        return MelFilterBank.frameCount(sampleCount, MelFilterBank.N_FFT, HOP_LENGTH);
    }

    /**
     * Extracts flat channel-major {@code [64, T]} Log-Mel features from 16 kHz mono PCM samples.
     * Returns an empty feature object when fewer than {@link #minSamples()} samples are provided.
     */
    public LogMelFeatures extract(float[] pcm16k) {
        if (pcm16k == null) {
            throw new IllegalArgumentException("pcm16k must not be null");
        }
        int frames = frameCount(pcm16k.length);
        if (frames == 0) {
            return new LogMelFeatures(new float[0], N_MELS, 0);
        }

        FrameScratch scratch = new FrameScratch(nFft, spectrumBins);
        float[] data = new float[N_MELS * frames];
        double[][] filterWeights = filterBank.getWeights();
        boolean centered = kind == GigaAmModelCatalog.PreprocessorKind.V2_CENTERED_400;
        for (int frame = 0; frame < frames; frame++) {
            int offset = frame * HOP_LENGTH;
            if (centered) {
                extractCenteredFrame(pcm16k, offset - V2_PAD, frame, frames, data, filterWeights, scratch);
            } else {
                extractUncenteredFrame(pcm16k, offset, frame, frames, data, filterWeights, scratch);
            }
        }
        return new LogMelFeatures(data, N_MELS, frames);
    }

    private void extractUncenteredFrame(
            float[] pcm16k,
            int offset,
            int frameIndex,
            int numFrames,
            float[] data,
            double[][] filterWeights,
            FrameScratch scratch
    ) {
        for (int i = 0; i < nFft; i++) {
            scratch.windowed[i] = pcm16k[offset + i] * window[i];
        }
        RealFft320.computePowerSpectrumInto(
                scratch.windowed,
                scratch.power,
                scratch.workReal,
                scratch.workImag
        );
        for (int mel = 0; mel < N_MELS; mel++) {
            data[mel * numFrames + frameIndex] =
                    MelFilterBank.scale(dotProduct(scratch.power, filterWeights[mel], spectrumBins));
        }
    }

    private void extractCenteredFrame(
            float[] pcm16k,
            int startIndex,
            int frameIndex,
            int numFrames,
            float[] data,
            double[][] filterWeights,
            FrameScratch scratch
    ) {
        int sampleCount = pcm16k.length;
        for (int i = 0; i < nFft; i++) {
            int sampleIndex = reflectIndex(startIndex + i, sampleCount);
            scratch.windowed[i] = pcm16k[sampleIndex] * window[i];
        }
        RealFft400.computePowerSpectrumInto(
                scratch.windowed,
                scratch.power,
                scratch.workReal,
                scratch.workImag
        );
        for (int mel = 0; mel < N_MELS; mel++) {
            data[mel * numFrames + frameIndex] =
                    MelFilterBank.scale(dotProduct(scratch.power, filterWeights[mel], spectrumBins));
        }
    }

    /**
     * Reflect-mode index mapping matching {@code np.pad(..., mode="reflect")} for
     * {@code length >= 2}, and clamping to {@code 0} when {@code length <= 1}.
     * Wraps periodically when the padding exceeds {@code length - 1} so short arrays never throw.
     */
    static int reflectIndex(int index, int length) {
        if (length <= 1) {
            return 0;
        }
        int period = 2 * (length - 1);
        int mod = index % period;
        if (mod < 0) {
            mod += period;
        }
        return mod < length ? mod : period - mod;
    }

    private static double dotProduct(double[] power, double[] weights, int binCount) {
        double sum = 0.0;
        for (int bin = 0; bin < binCount; bin++) {
            sum += power[bin] * weights[bin];
        }
        return sum;
    }

    private static final class FrameScratch {
        private final double[] windowed;
        private final double[] power;
        private final double[] workReal;
        private final double[] workImag;

        FrameScratch(int nFft, int spectrumBins) {
            this.windowed = new double[nFft];
            this.power = new double[spectrumBins];
            this.workReal = new double[nFft];
            this.workImag = new double[nFft];
        }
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
