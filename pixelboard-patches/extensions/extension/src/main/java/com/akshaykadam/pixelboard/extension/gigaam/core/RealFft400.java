package com.akshaykadam.pixelboard.extension.gigaam.core;

/**
 * Pure Java 400-point real FFT using {@code 400 = 5 x 80 = 5 x (5 x 16)}
 * (nested radix-5 x radix-5 x radix-2 Cooley-Tukey) to compute the 201-bin
 * power spectrum ({@code Re^2 + Im^2}) in double precision.
 *
 * <p>Stateless and thread-safe: all twiddle tables are immutable and computed once.
 * Zero allocations occur in {@link #computePowerSpectrumInto(double[], double[], double[], double[])}.
 */
public final class RealFft400 {
    public static final int SIZE = 400;
    public static final int SPECTRUM_BINS = SIZE / 2 + 1;

    private static final int RADIX_5 = 5;
    private static final int SUB_FFT_80 = 80;
    private static final int SUB_FFT_16 = 16;
    private static final int SUB_FFT_16_BITS = 4;
    private static final int HALF_SUB_FFT_16 = SUB_FFT_16 / 2;
    private static final int TWIDDLE_ROWS = RADIX_5 - 1;
    private static final double TWO_PI = 2.0 * Math.PI;
    private static final double FOUR_PI = 4.0 * Math.PI;
    private static final double NEG_TWO_PI = -TWO_PI;

    private static final double C1 = Math.cos(TWO_PI / RADIX_5);
    private static final double S1 = -Math.sin(TWO_PI / RADIX_5);
    private static final double C2 = Math.cos(FOUR_PI / RADIX_5);
    private static final double S2 = -Math.sin(FOUR_PI / RADIX_5);

    private static final int[] BIT_REV_16 = createBitRev16();
    private static final double[] TWIDDLE_16_RE = createTwiddleRe(HALF_SUB_FFT_16, SUB_FFT_16);
    private static final double[] TWIDDLE_16_IM = createTwiddleIm(HALF_SUB_FFT_16, SUB_FFT_16);
    private static final double[] TWIDDLE_80_RE = createRadix5TwiddleRe(SUB_FFT_16, SUB_FFT_80);
    private static final double[] TWIDDLE_80_IM = createRadix5TwiddleIm(SUB_FFT_16, SUB_FFT_80);
    private static final double[] TWIDDLE_400_RE = createRadix5TwiddleRe(SUB_FFT_80, SIZE);
    private static final double[] TWIDDLE_400_IM = createRadix5TwiddleIm(SUB_FFT_80, SIZE);

    private RealFft400() {
    }

    /** Computes and returns the 201-bin power spectrum for a 400-sample real frame. */
    public static double[] computePowerSpectrum(double[] frame) {
        double[] output = new double[SPECTRUM_BINS];
        computePowerSpectrum(frame, output);
        return output;
    }

    /** Computes the 201-bin power spectrum for a 400-sample real frame into {@code output}. */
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

        // Step 1: 5 sub-FFTs of length 80, each computed as 5 x 16-pt radix-2 + radix-5 combine.
        for (int n1 = 0; n1 < RADIX_5; n1++) {
            runSubFft80(n1, frame, workReal, workImag);
        }
        // Step 2: outer radix-5 combine over k2 = 0..79, emitting bins 0..200.
        for (int k2 = 0; k2 < SUB_FFT_80; k2++) {
            combineOuterRadix5(k2, output, workReal, workImag);
        }
    }

    private static void runSubFft80(
            int n1,
            double[] frame,
            double[] workReal,
            double[] workImag
    ) {
        int base80 = n1 * SUB_FFT_80;
        for (int m1 = 0; m1 < RADIX_5; m1++) {
            loadAndRunSubFft16(base80 + m1 * SUB_FFT_16, n1 + RADIX_5 * m1, frame, workReal, workImag);
        }
        for (int j2 = 0; j2 < SUB_FFT_16; j2++) {
            combineInnerRadix5InPlace(base80, j2, workReal, workImag);
        }
    }

    private static void loadAndRunSubFft16(
            int base16,
            int sampleOffset,
            double[] frame,
            double[] workReal,
            double[] workImag
    ) {
        for (int m2 = 0; m2 < SUB_FFT_16; m2++) {
            int dest = base16 + BIT_REV_16[m2];
            workReal[dest] = frame[25 * m2 + sampleOffset];
            workImag[dest] = 0.0;
        }
        int halfSize = 1;
        while (halfSize < SUB_FFT_16) {
            int size = halfSize * 2;
            int stride = HALF_SUB_FFT_16 / halfSize;
            int end = base16 + SUB_FFT_16;
            for (int blockStart = base16; blockStart < end; blockStart += size) {
                for (int j = 0; j < halfSize; j++) {
                    int twIndex = j * stride;
                    double wr = TWIDDLE_16_RE[twIndex];
                    double wi = TWIDDLE_16_IM[twIndex];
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
            halfSize *= 2;
        }
    }

    private static void combineInnerRadix5InPlace(
            int base80,
            int j2,
            double[] workReal,
            double[] workImag
    ) {
        int i0 = base80 + j2;
        int i1 = base80 + SUB_FFT_16 + j2;
        int i2 = base80 + 2 * SUB_FFT_16 + j2;
        int i3 = base80 + 3 * SUB_FFT_16 + j2;
        int i4 = base80 + 4 * SUB_FFT_16 + j2;

        double z0Re = workReal[i0];
        double z0Im = workImag[i0];
        double z1Re = mulRe(workReal[i1], workImag[i1], TWIDDLE_80_RE[j2], TWIDDLE_80_IM[j2]);
        double z1Im = mulIm(workReal[i1], workImag[i1], TWIDDLE_80_RE[j2], TWIDDLE_80_IM[j2]);
        int tw2 = SUB_FFT_16 + j2;
        double z2Re = mulRe(workReal[i2], workImag[i2], TWIDDLE_80_RE[tw2], TWIDDLE_80_IM[tw2]);
        double z2Im = mulIm(workReal[i2], workImag[i2], TWIDDLE_80_RE[tw2], TWIDDLE_80_IM[tw2]);
        int tw3 = 2 * SUB_FFT_16 + j2;
        double z3Re = mulRe(workReal[i3], workImag[i3], TWIDDLE_80_RE[tw3], TWIDDLE_80_IM[tw3]);
        double z3Im = mulIm(workReal[i3], workImag[i3], TWIDDLE_80_RE[tw3], TWIDDLE_80_IM[tw3]);
        int tw4 = 3 * SUB_FFT_16 + j2;
        double z4Re = mulRe(workReal[i4], workImag[i4], TWIDDLE_80_RE[tw4], TWIDDLE_80_IM[tw4]);
        double z4Im = mulIm(workReal[i4], workImag[i4], TWIDDLE_80_RE[tw4], TWIDDLE_80_IM[tw4]);

        double t1Re = z1Re + z4Re;
        double t1Im = z1Im + z4Im;
        double d1Re = z1Re - z4Re;
        double d1Im = z1Im - z4Im;
        double t2Re = z2Re + z3Re;
        double t2Im = z2Im + z3Im;
        double d2Re = z2Re - z3Re;
        double d2Im = z2Im - z3Im;

        workReal[i0] = z0Re + t1Re + t2Re;
        workImag[i0] = z0Im + t1Im + t2Im;

        workReal[i1] = z0Re + C1 * t1Re + C2 * t2Re - S1 * d1Im - S2 * d2Im;
        workImag[i1] = z0Im + C1 * t1Im + C2 * t2Im + S1 * d1Re + S2 * d2Re;

        workReal[i2] = z0Re + C2 * t1Re + C1 * t2Re - S2 * d1Im + S1 * d2Im;
        workImag[i2] = z0Im + C2 * t1Im + C1 * t2Im + S2 * d1Re - S1 * d2Re;

        workReal[i3] = z0Re + C2 * t1Re + C1 * t2Re + S2 * d1Im - S1 * d2Im;
        workImag[i3] = z0Im + C2 * t1Im + C1 * t2Im - S2 * d1Re + S1 * d2Re;

        workReal[i4] = z0Re + C1 * t1Re + C2 * t2Re + S1 * d1Im + S2 * d2Im;
        workImag[i4] = z0Im + C1 * t1Im + C2 * t2Im - S1 * d1Re - S2 * d2Re;
    }

    private static void combineOuterRadix5(
            int k2,
            double[] output,
            double[] workReal,
            double[] workImag
    ) {
        double z0Re = workReal[k2];
        double z0Im = workImag[k2];
        int i1 = SUB_FFT_80 + k2;
        int i2 = 2 * SUB_FFT_80 + k2;
        int i3 = 3 * SUB_FFT_80 + k2;
        int i4 = 4 * SUB_FFT_80 + k2;

        double z1Re = mulRe(workReal[i1], workImag[i1], TWIDDLE_400_RE[k2], TWIDDLE_400_IM[k2]);
        double z1Im = mulIm(workReal[i1], workImag[i1], TWIDDLE_400_RE[k2], TWIDDLE_400_IM[k2]);
        int tw2 = SUB_FFT_80 + k2;
        double z2Re = mulRe(workReal[i2], workImag[i2], TWIDDLE_400_RE[tw2], TWIDDLE_400_IM[tw2]);
        double z2Im = mulIm(workReal[i2], workImag[i2], TWIDDLE_400_RE[tw2], TWIDDLE_400_IM[tw2]);
        int tw3 = 2 * SUB_FFT_80 + k2;
        double z3Re = mulRe(workReal[i3], workImag[i3], TWIDDLE_400_RE[tw3], TWIDDLE_400_IM[tw3]);
        double z3Im = mulIm(workReal[i3], workImag[i3], TWIDDLE_400_RE[tw3], TWIDDLE_400_IM[tw3]);
        int tw4 = 3 * SUB_FFT_80 + k2;
        double z4Re = mulRe(workReal[i4], workImag[i4], TWIDDLE_400_RE[tw4], TWIDDLE_400_IM[tw4]);
        double z4Im = mulIm(workReal[i4], workImag[i4], TWIDDLE_400_RE[tw4], TWIDDLE_400_IM[tw4]);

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
        output[SUB_FFT_80 + k2] = k1Re * k1Re + k1Im * k1Im;

        int bin2 = 2 * SUB_FFT_80 + k2;
        if (bin2 < SPECTRUM_BINS) {
            double k2Re = z0Re + C2 * t1Re + C1 * t2Re - S2 * d1Im + S1 * d2Im;
            double k2Im = z0Im + C2 * t1Im + C1 * t2Im + S2 * d1Re - S1 * d2Re;
            output[bin2] = k2Re * k2Re + k2Im * k2Im;
        }
    }

    private static double mulRe(double ar, double ai, double br, double bi) {
        return ar * br - ai * bi;
    }

    private static double mulIm(double ar, double ai, double br, double bi) {
        return ar * bi + ai * br;
    }

    private static int[] createBitRev16() {
        int[] table = new int[SUB_FFT_16];
        for (int value = 0; value < SUB_FFT_16; value++) {
            int remaining = value;
            int reversed = 0;
            for (int i = 0; i < SUB_FFT_16_BITS; i++) {
                reversed = (reversed << 1) | (remaining & 1);
                remaining >>>= 1;
            }
            table[value] = reversed;
        }
        return table;
    }

    private static double[] createTwiddleRe(int count, int size) {
        double[] table = new double[count];
        for (int j = 0; j < count; j++) {
            table[j] = Math.cos(NEG_TWO_PI * j / size);
        }
        return table;
    }

    private static double[] createTwiddleIm(int count, int size) {
        double[] table = new double[count];
        for (int j = 0; j < count; j++) {
            table[j] = Math.sin(NEG_TWO_PI * j / size);
        }
        return table;
    }

    private static double[] createRadix5TwiddleRe(int subSize, int totalSize) {
        double[] table = new double[TWIDDLE_ROWS * subSize];
        for (int index = 0; index < table.length; index++) {
            int n1 = index / subSize + 1;
            int k2 = index % subSize;
            table[index] = Math.cos(NEG_TWO_PI * n1 * k2 / totalSize);
        }
        return table;
    }

    private static double[] createRadix5TwiddleIm(int subSize, int totalSize) {
        double[] table = new double[TWIDDLE_ROWS * subSize];
        for (int index = 0; index < table.length; index++) {
            int n1 = index / subSize + 1;
            int k2 = index % subSize;
            table[index] = Math.sin(NEG_TWO_PI * n1 * k2 / totalSize);
        }
        return table;
    }
}
