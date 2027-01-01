package com.akshaykadam.pixelboard.extension.gigaam.core;

/**
 * HTK mel filterbank without area normalization ({@code mel_scale="htk"}, {@code norm=None}),
 * matching {@code torchaudio.functional.melscale_fbanks} and GigaAM preprocessing parameters.
 */
public final class MelFilterBank {
    public static final int SAMPLE_RATE = 16_000;
    public static final int N_FFT = 320;
    public static final int WIN_LENGTH = 320;
    public static final int HOP_LENGTH = 160;
    public static final int N_MELS = 64;
    public static final int SPECTRUM_BINS = N_FFT / 2 + 1;

    private static final double MEL_SCALE_FACTOR = 2595.0;
    private static final double MEL_CORNER_HZ = 700.0;
    private static final double MIN_ENERGY = 1e-9;
    private static final double MAX_ENERGY = 1e9;
    private static final double HANN_HALF = 0.5;
    private static final double TWO_PI = 2.0 * Math.PI;

    private final int sampleRate;
    private final int nMels;
    private final int nFft;
    private final double fMin;
    private final double fMax;
    private final int nFreqs;
    private final double[][] weights;

    public MelFilterBank() {
        this(SAMPLE_RATE, N_MELS, N_FFT, 0.0, SAMPLE_RATE / 2.0);
    }

    public MelFilterBank(int sampleRate, int nMels, int nFft, double fMin, double fMax) {
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive, got " + sampleRate);
        }
        if (nMels <= 0) {
            throw new IllegalArgumentException("nMels must be positive, got " + nMels);
        }
        if (nFft < 2) {
            throw new IllegalArgumentException("nFft must be >= 2, got " + nFft);
        }
        if (nFft % 2 != 0) {
            throw new IllegalArgumentException("nFft must be even, got " + nFft);
        }
        double nyquist = sampleRate / 2.0;
        if (!Double.isFinite(fMin) || fMin < 0.0) {
            throw new IllegalArgumentException("fMin must be finite and non-negative, got " + fMin);
        }
        if (!Double.isFinite(fMax) || fMax <= fMin) {
            throw new IllegalArgumentException("fMax (" + fMax + ") must be finite and greater than fMin (" + fMin + ")");
        }
        if (fMax > nyquist) {
            throw new IllegalArgumentException("fMax (" + fMax + ") must not exceed Nyquist (" + nyquist + ")");
        }
        this.sampleRate = sampleRate;
        this.nMels = nMels;
        this.nFft = nFft;
        this.fMin = fMin;
        this.fMax = fMax;
        this.nFreqs = nFft / 2 + 1;
        this.weights = build();
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getNMels() {
        return nMels;
    }

    public int getNFft() {
        return nFft;
    }

    public double getFMin() {
        return fMin;
    }

    public double getFMax() {
        return fMax;
    }

    /** Returns the triangular filter weight for {@code mel} channel and FFT {@code bin}. */
    public double weight(int mel, int bin) {
        return weights[mel][bin];
    }

    double[][] getWeights() {
        return weights;
    }

    /** Converts frequency in Hz to the HTK mel scale. */
    public static double hzToMel(double hz) {
        return MEL_SCALE_FACTOR * Math.log10(1.0 + hz / MEL_CORNER_HZ);
    }

    /** Converts HTK mel value back to frequency in Hz. */
    public static double melToHz(double mel) {
        return MEL_CORNER_HZ * (Math.pow(10.0, mel / MEL_SCALE_FACTOR) - 1.0);
    }

    /** Number of STFT frames for {@code center = false} ({@code torch.stft} convention). */
    public static int frameCount(int sampleCount, int nFft, int hopLength) {
        if (nFft <= 0) {
            throw new IllegalArgumentException("nFft must be positive, got " + nFft);
        }
        if (hopLength <= 0) {
            throw new IllegalArgumentException("hopLength must be positive, got " + hopLength);
        }
        return sampleCount < nFft ? 0 : 1 + (sampleCount - nFft) / hopLength;
    }

    /** Periodic Hann window matching {@code torch.hann_window} default. */
    public static double[] hannWindow(int length) {
        if (length <= 0) {
            throw new IllegalArgumentException("length must be positive, got " + length);
        }
        double[] window = new double[length];
        for (int index = 0; index < length; index++) {
            window[index] = HANN_HALF - HANN_HALF * Math.cos(TWO_PI * index / length);
        }
        return window;
    }

    /** GigaAM {@code SpecScaler}: {@code ln(clamp(value, 1e-9, 1e9))}, mapping NaN to {@code 1e-9}. */
    public static float scale(double value) {
        double clamped;
        if (Double.isNaN(value) || value < MIN_ENERGY) {
            clamped = MIN_ENERGY;
        } else if (value > MAX_ENERGY) {
            clamped = MAX_ENERGY;
        } else {
            clamped = value;
        }
        return (float) Math.log(clamped);
    }

    private double[][] build() {
        double nyquist = sampleRate / 2.0;
        double[] allFreqs = new double[nFreqs];
        for (int index = 0; index < nFreqs; index++) {
            allFreqs[index] = index * nyquist / (nFreqs - 1);
        }
        double melMin = hzToMel(fMin);
        double melMax = hzToMel(fMax);
        double[] hzPoints = new double[nMels + 2];
        for (int index = 0; index < hzPoints.length; index++) {
            double mel = melMin + index * (melMax - melMin) / (nMels + 1);
            hzPoints[index] = melToHz(mel);
        }

        double[][] bank = new double[nMels][nFreqs];
        for (int mel = 0; mel < nMels; mel++) {
            double left = hzPoints[mel];
            double center = hzPoints[mel + 1];
            double right = hzPoints[mel + 2];
            double[] row = bank[mel];
            for (int bin = 0; bin < nFreqs; bin++) {
                double freq = allFreqs[bin];
                double down = (freq - left) / (center - left);
                double up = (right - freq) / (right - center);
                double value = Math.min(down, up);
                row[bin] = value > 0.0 ? value : 0.0;
            }
        }
        return bank;
    }
}
