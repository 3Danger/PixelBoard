package com.akshaykadam.pixelboard.extension.gigaam.core;

/**
 * Pure Java 320-point real FFT using {@code 320 = 5 x 64} (radix-5 x radix-2 Cooley-Tukey)
 * to compute the 161-bin power spectrum ({@code Re^2 + Im^2}) in double precision.
 *
 * <p>Stateless and thread-safe: all twiddle tables are immutable and computed once.
 * Zero allocations occur in {@link #computePowerSpectrumInto(double[], double[], double[], double[])}.
 */
public final class RealFft320 {
    public static final int SIZE = 320;
    public static final int SPECTRUM_BINS = SIZE / 2 + 1;

    private static final int RADIX_5 = 5;
    private static final int SUB_FFT_SIZE = 64;
    private static final int SUB_FFT_BITS = 6;
    private static final int HALF_SUB_FFT = SUB_FFT_SIZE / 2;
    private static final int TWIDDLE_320_ROWS = RADIX_5 - 1;
    private static final double TWO_PI = 2.0 * Math.PI;
    private static final double FOUR_PI = 4.0 * Math.PI;
    private static final double NEG_TWO_PI = -TWO_PI;
    private static final int RADIX_5_BRANCH_1 = 1;
    private static final int RADIX_5_BRANCH_2 = 2;
    private static final int RADIX_5_BRANCH_3 = 3;
    private static final int RADIX_5_BRANCH_4 = 4;

    private static final double C1 = Math.cos(TWO_PI / RADIX_5);
    private static final double S1 = -Math.sin(TWO_PI / RADIX_5);
    private static final double C2 = Math.cos(FOUR_PI / RADIX_5);
    private static final double S2 = -Math.sin(FOUR_PI / RADIX_5);

    private static final int[] BIT_REV_64 = createBitRev64();
    private static final double[] TWIDDLE_64_RE = createTwiddle64Re();
    private static final double[] TWIDDLE_64_IM = createTwiddle64Im();
    private static final double[] TWIDDLE_320_RE = createTwiddle320Re();
    private static final double[] TWIDDLE_320_IM = createTwiddle320Im();

    private RealFft320() {
    }

    /** Computes and returns the 161-bin power spectrum for a 320-sample real frame. */
    public static double[] computePowerSpectrum(double[] frame) {
        double[] output = new double[SPECTRUM_BINS];
        computePowerSpectrum(frame, output);
        return output;
    }

    /** Computes the 161-bin power spectrum for a 320-sample real frame into {@code output}. */
    public static void computePowerSpectrum(double[] frame, double[] output) {
        computePowerSpectrumInto(frame, output, new double[SIZE], new double[SIZE]);
    }

    /** Zero-allocation variant accepting caller-owned scratch arrays. */
    public static void computePowerSpectrumInto(
            double[] frame,
            double[] output,
            double[] workReal,
            double[] workImag
    ) {
        if (frame == null || frame.length != SIZE) {
            int length = frame == null ? -1 : frame.length;
            throw new IllegalArgumentException("Expected frame of length " + SIZE + ", got " + length);
        }
        if (output == null || output.length != SPECTRUM_BINS) {
            int length = output == null ? -1 : output.length;
            throw new IllegalArgumentException(
                    "Expected output of length " + SPECTRUM_BINS + ", got " + length
            );
        }
        if (workReal == null || workReal.length != SIZE) {
            int length = workReal == null ? -1 : workReal.length;
            throw new IllegalArgumentException("Expected workReal of length " + SIZE + ", got " + length);
        }
        if (workImag == null || workImag.length != SIZE) {
            int length = workImag == null ? -1 : workImag.length;
            throw new IllegalArgumentException("Expected workImag of length " + SIZE + ", got " + length);
        }

        for (int n1 = 0; n1 < RADIX_5; n1++) {
            loadAndRunSubFft(n1, frame, workReal, workImag);
        }
        for (int k2 = 0; k2 < SUB_FFT_SIZE; k2++) {
            combineRadix5AtBin(k2, output, workReal, workImag);
        }
    }

    private static void loadAndRunSubFft(
            int n1,
            double[] frame,
            double[] workReal,
            double[] workImag
    ) {
        int base = n1 * SUB_FFT_SIZE;
        for (int n2 = 0; n2 < SUB_FFT_SIZE; n2++) {
            int dest = base + BIT_REV_64[n2];
            workReal[dest] = frame[RADIX_5 * n2 + n1];
            workImag[dest] = 0.0;
        }
        int halfSize = 1;
        while (halfSize < SUB_FFT_SIZE) {
            runButterflyStage(base, halfSize, workReal, workImag);
            halfSize *= 2;
        }
    }

    private static void runButterflyStage(
            int base,
            int halfSize,
            double[] workReal,
            double[] workImag
    ) {
        int size = halfSize * 2;
        int stride = HALF_SUB_FFT / halfSize;
        int end = base + SUB_FFT_SIZE;
        for (int blockStart = base; blockStart < end; blockStart += size) {
            runButterflyBlock(blockStart, halfSize, stride, workReal, workImag);
        }
    }

    private static void runButterflyBlock(
            int blockStart,
            int halfSize,
            int stride,
            double[] workReal,
            double[] workImag
    ) {
        for (int j = 0; j < halfSize; j++) {
            int twIndex = j * stride;
            double wr = TWIDDLE_64_RE[twIndex];
            double wi = TWIDDLE_64_IM[twIndex];
            int upper = blockStart + j;
            int lower = upper + halfSize;
            double tr = wr * workReal[lower] - wi * workImag[lower];
            double ti = wr * workImag[lower] + wi * workReal[lower];
            workReal[lower] = workReal[upper] - tr;
            workImag[lower] = workImag[upper] - ti;
            workReal[upper] += tr;
            workImag[upper] += ti;
        }
    }

    private static void combineRadix5AtBin(
            int k2,
            double[] output,
            double[] workReal,
            double[] workImag
    ) {
        double z0Re = workReal[k2];
        double z0Im = workImag[k2];
        double z1Re = twiddleRe(RADIX_5_BRANCH_1, k2, workReal, workImag);
        double z1Im = twiddleIm(RADIX_5_BRANCH_1, k2, workReal, workImag);
        double z2Re = twiddleRe(RADIX_5_BRANCH_2, k2, workReal, workImag);
        double z2Im = twiddleIm(RADIX_5_BRANCH_2, k2, workReal, workImag);
        double z3Re = twiddleRe(RADIX_5_BRANCH_3, k2, workReal, workImag);
        double z3Im = twiddleIm(RADIX_5_BRANCH_3, k2, workReal, workImag);
        double z4Re = twiddleRe(RADIX_5_BRANCH_4, k2, workReal, workImag);
        double z4Im = twiddleIm(RADIX_5_BRANCH_4, k2, workReal, workImag);

        double t1Re = z1Re + z4Re;
        double t1Im = z1Im + z4Im;
        double d1Re = z1Re - z4Re;
        double d1Im = z1Im - z4Im;
        double t2Re = z2Re + z3Re;
        double t2Im = z2Im + z3Im;
        double d2Re = z2Re - z3Re;
        double d2Im = z2Im - z3Im;

        double k0Re = z0Re + t1Re + t2Re;
        double k0Im = z0Im + t1Im + t2Im;
        output[k2] = k0Re * k0Re + k0Im * k0Im;

        double k1Re = z0Re + C1 * t1Re + C2 * t2Re - S1 * d1Im - S2 * d2Im;
        double k1Im = z0Im + C1 * t1Im + C2 * t2Im + S1 * d1Re + S2 * d2Re;
        output[SUB_FFT_SIZE + k2] = k1Re * k1Re + k1Im * k1Im;

        int bin2 = 2 * SUB_FFT_SIZE + k2;
        if (bin2 < SPECTRUM_BINS) {
            double k2Re = z0Re + C2 * t1Re + C1 * t2Re - S2 * d1Im + S1 * d2Im;
            double k2Im = z0Im + C2 * t1Im + C1 * t2Im + S2 * d1Re - S1 * d2Re;
            output[bin2] = k2Re * k2Re + k2Im * k2Im;
        }
    }

    private static double twiddleRe(int n1, int k2, double[] workReal, double[] workImag) {
        int src = n1 * SUB_FFT_SIZE + k2;
        int tw = (n1 - 1) * SUB_FFT_SIZE + k2;
        return workReal[src] * TWIDDLE_320_RE[tw] - workImag[src] * TWIDDLE_320_IM[tw];
    }

    private static double twiddleIm(int n1, int k2, double[] workReal, double[] workImag) {
        int src = n1 * SUB_FFT_SIZE + k2;
        int tw = (n1 - 1) * SUB_FFT_SIZE + k2;
        return workReal[src] * TWIDDLE_320_IM[tw] + workImag[src] * TWIDDLE_320_RE[tw];
    }

    private static int[] createBitRev64() {
        int[] table = new int[SUB_FFT_SIZE];
        for (int value = 0; value < SUB_FFT_SIZE; value++) {
            table[value] = reverseBits6(value);
        }
        return table;
    }

    private static double[] createTwiddle64Re() {
        double[] table = new double[HALF_SUB_FFT];
        for (int j = 0; j < HALF_SUB_FFT; j++) {
            table[j] = Math.cos(NEG_TWO_PI * j / SUB_FFT_SIZE);
        }
        return table;
    }

    private static double[] createTwiddle64Im() {
        double[] table = new double[HALF_SUB_FFT];
        for (int j = 0; j < HALF_SUB_FFT; j++) {
            table[j] = Math.sin(NEG_TWO_PI * j / SUB_FFT_SIZE);
        }
        return table;
    }

    private static double[] createTwiddle320Re() {
        double[] table = new double[TWIDDLE_320_ROWS * SUB_FFT_SIZE];
        for (int index = 0; index < table.length; index++) {
            int n1 = index / SUB_FFT_SIZE + 1;
            int k2 = index % SUB_FFT_SIZE;
            table[index] = Math.cos(NEG_TWO_PI * n1 * k2 / SIZE);
        }
        return table;
    }

    private static double[] createTwiddle320Im() {
        double[] table = new double[TWIDDLE_320_ROWS * SUB_FFT_SIZE];
        for (int index = 0; index < table.length; index++) {
            int n1 = index / SUB_FFT_SIZE + 1;
            int k2 = index % SUB_FFT_SIZE;
            table[index] = Math.sin(NEG_TWO_PI * n1 * k2 / SIZE);
        }
        return table;
    }

    private static int reverseBits6(int value) {
        int remaining = value;
        int reversed = 0;
        for (int i = 0; i < SUB_FFT_BITS; i++) {
            reversed = (reversed << 1) | (remaining & 1);
            remaining >>>= 1;
        }
        return reversed;
    }
}
