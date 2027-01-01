package com.akshaykadam.pixelboard.extension.gigaam.core;

/**
 * Extracts non-negative token IDs ({@code head = 0}, {@code batch = 0}) from
 * {@code [steps, heads, batch]} outputs produced by GigaAM v4 {@code rnnt_advance.onnx},
 * and provides NaN-safe greedy RNN-T decoding step helpers.
 */
public final class RnntTokenExtractor {
    public static final int DEFAULT_BLANK_ID = 1024;
    public static final int DEFAULT_MAX_SYMBOLS_PER_STEP = 3;
    public static final int NO_TOKEN = -1;

    private static final int[] EMPTY_TOKENS = new int[0];

    private RnntTokenExtractor() {
    }

    public static int[] extractFromLongs(long[] data, int steps, int heads, int batch) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        int stride = validateFlatShape(data.length, steps, heads, batch);
        if (stride == 0) {
            return EMPTY_TOKENS;
        }
        int[] buffer = new int[steps];
        int count = 0;
        for (int step = 0; step < steps; step++) {
            int token = extractTokenId(data[step * stride]);
            if (token >= 0) {
                buffer[count++] = token;
            }
        }
        return trimToLength(buffer, count);
    }

    public static int[] extractFromInts(int[] data, int steps, int heads, int batch) {
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        int stride = validateFlatShape(data.length, steps, heads, batch);
        if (stride == 0) {
            return EMPTY_TOKENS;
        }
        int[] buffer = new int[steps];
        int count = 0;
        for (int step = 0; step < steps; step++) {
            int token = data[step * stride];
            if (token >= 0) {
                buffer[count++] = token;
            }
        }
        return trimToLength(buffer, count);
    }

    public static int[] extractFromLongs(long[][][] data) {
        if (data == null || data.length == 0) {
            return EMPTY_TOKENS;
        }
        int[] buffer = new int[data.length];
        int count = 0;
        for (long[][] stepHeads : data) {
            if (stepHeads != null && stepHeads.length > 0) {
                long[] headZero = stepHeads[0];
                if (headZero != null && headZero.length > 0) {
                    int token = extractTokenId(headZero[0]);
                    if (token >= 0) {
                        buffer[count++] = token;
                    }
                }
            }
        }
        return trimToLength(buffer, count);
    }

    public static int[] extractFromInts(int[][][] data) {
        if (data == null || data.length == 0) {
            return EMPTY_TOKENS;
        }
        int[] buffer = new int[data.length];
        int count = 0;
        for (int[][] stepHeads : data) {
            if (stepHeads != null && stepHeads.length > 0) {
                int[] headZero = stepHeads[0];
                if (headZero != null && headZero.length > 0 && headZero[0] >= 0) {
                    buffer[count++] = headZero[0];
                }
            }
        }
        return trimToLength(buffer, count);
    }

    /**
     * Extracts valid non-negative, non-blank token IDs from a flat {@code long[]} output.
     */
    public static int[] extractFromLongs(long[] raw, int blankId) {
        if (raw == null) {
            throw new IllegalArgumentException("raw must not be null");
        }
        if (raw.length == 0) {
            return EMPTY_TOKENS;
        }
        int[] buffer = new int[raw.length];
        int count = 0;
        for (long value : raw) {
            int token = extractTokenId(value);
            if (token >= 0 && token != blankId) {
                buffer[count++] = token;
            }
        }
        return trimToLength(buffer, count);
    }

    /**
     * Extracts valid non-negative, non-blank token IDs from a flat {@code int[]} output.
     */
    public static int[] extractFromInts(int[] raw, int blankId) {
        if (raw == null) {
            throw new IllegalArgumentException("raw must not be null");
        }
        if (raw.length == 0) {
            return EMPTY_TOKENS;
        }
        int[] buffer = new int[raw.length];
        int count = 0;
        for (int value : raw) {
            if (value >= 0 && value != blankId) {
                buffer[count++] = value;
            }
        }
        return trimToLength(buffer, count);
    }

    /**
     * Extracts non-negative, non-blank token IDs ({@code head = 0}, {@code batch = 0}) from an
     * ONNX output value typed as flat {@code long[]}/{@code int[]} or nested 3D
     * {@code [steps][heads][batch]} arrays of {@code long}/{@code int}.
     */
    public static int[] extractFromNestedOutput(Object ortValue, int blankId) {
        if (ortValue instanceof long[]) {
            return extractFromLongs((long[]) ortValue, blankId);
        }
        if (ortValue instanceof int[]) {
            return extractFromInts((int[]) ortValue, blankId);
        }
        if (ortValue instanceof Object[]) {
            Object[] steps = (Object[]) ortValue;
            if (steps.length == 0) {
                return EMPTY_TOKENS;
            }
            int[] buffer = new int[steps.length];
            int count = 0;
            for (int stepIndex = 0; stepIndex < steps.length; stepIndex++) {
                int token = extractHeadZeroBatchZero(steps[stepIndex], stepIndex);
                if (token >= 0 && token != blankId) {
                    buffer[count++] = token;
                }
            }
            return trimToLength(buffer, count);
        }
        String typeName = ortValue == null ? "null" : ortValue.getClass().getSimpleName();
        throw new IllegalArgumentException("Unexpected RNN-T tokens tensor type: " + typeName);
    }

    /** Converts a raw long token ID to {@code int}, mapping negatives to {@link #NO_TOKEN}. */
    public static int extractTokenId(long rawToken) {
        if (rawToken < 0L) {
            return NO_TOKEN;
        }
        if (rawToken > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Token ID exceeds Integer.MAX_VALUE");
        }
        return (int) rawToken;
    }

    /** Converts a raw int token ID, mapping negatives to {@link #NO_TOKEN}. */
    public static int extractTokenId(int rawToken) {
        return rawToken >= 0 ? rawToken : NO_TOKEN;
    }

    /**
     * NaN-safe argmax over {@code logits}, returning {@link #NO_TOKEN} if empty or all-NaN.
     */
    public static int argmax(float[] logits) {
        if (logits == null || logits.length == 0) {
            return NO_TOKEN;
        }
        return argmax(logits, 0, logits.length);
    }

    /**
     * NaN-safe argmax over {@code logits[offset .. offset + length)}, returning index relative
     * to {@code offset}, or {@link #NO_TOKEN} if {@code length == 0} or all entries are NaN.
     */
    public static int argmax(float[] logits, int offset, int length) {
        if (logits == null) {
            throw new IllegalArgumentException("logits must not be null");
        }
        if (offset < 0 || length < 0 || offset > logits.length - length) {
            throw new IllegalArgumentException(
                    "Invalid slice [offset=" + offset + ", length=" + length
                            + "] for logits length " + logits.length
            );
        }
        int bestIndex = NO_TOKEN;
        float bestValue = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < length; i++) {
            float value = logits[offset + i];
            if (!Float.isNaN(value) && (bestIndex == NO_TOKEN || value > bestValue)) {
                bestValue = value;
                bestIndex = i;
            }
        }
        return bestIndex;
    }

    /**
     * Greedy RNN-T step selecting the NaN-safe argmax token, falling back to {@code blankId}
     * if {@code logits} is empty or contains only NaN values.
     */
    public static int greedyStep(float[] logits, int blankId) {
        int best = argmax(logits);
        return best == NO_TOKEN ? blankId : best;
    }

    /** Returns true when greedy RNN-T decoding should advance to the next encoder frame. */
    public static boolean shouldAdvanceTime(int tokenId, int symbolsEmittedThisStep) {
        return shouldAdvanceTime(
                tokenId,
                symbolsEmittedThisStep,
                DEFAULT_BLANK_ID,
                DEFAULT_MAX_SYMBOLS_PER_STEP
        );
    }

    /** Returns true when greedy RNN-T decoding should advance to the next encoder frame. */
    public static boolean shouldAdvanceTime(
            int tokenId,
            int symbolsEmittedThisStep,
            int blankId,
            int maxSymbolsPerStep
    ) {
        if (maxSymbolsPerStep < 1) {
            throw new IllegalArgumentException(
                    "maxSymbolsPerStep must be >= 1, got " + maxSymbolsPerStep
            );
        }
        return tokenId == NO_TOKEN
                || tokenId == blankId
                || symbolsEmittedThisStep >= maxSymbolsPerStep;
    }

    private static int extractHeadZeroBatchZero(Object rawStep, int stepIndex) {
        if (!(rawStep instanceof Object[])) {
            throw new IllegalArgumentException("Expected heads array at RNN-T step " + stepIndex);
        }
        Object[] heads = (Object[]) rawStep;
        if (heads.length == 0) {
            return NO_TOKEN;
        }
        Object headZero = heads[0];
        if (headZero instanceof long[]) {
            long[] batch = (long[]) headZero;
            return batch.length == 0 ? NO_TOKEN : extractTokenId(batch[0]);
        }
        if (headZero instanceof int[]) {
            int[] batch = (int[]) headZero;
            return batch.length == 0 ? NO_TOKEN : extractTokenId(batch[0]);
        }
        throw new IllegalArgumentException("Expected long[] or int[] at RNN-T [" + stepIndex + "][0]");
    }

    private static int validateFlatShape(int dataSize, int steps, int heads, int batch) {
        if (steps < 0 || heads < 0 || batch < 0) {
            throw new IllegalArgumentException(
                    "Shape dimensions must be non-negative: [" + steps + ", " + heads + ", " + batch + "]"
            );
        }
        if (steps == 0 || heads == 0 || batch == 0) {
            return 0;
        }
        long stride = (long) heads * (long) batch;
        if (stride > (long) dataSize / (long) steps) {
            throw new IllegalArgumentException(
                    "Buffer size " + dataSize + " is smaller than required for shape ["
                            + steps + ", " + heads + ", " + batch + "]"
            );
        }
        return (int) stride;
    }

    private static int[] trimToLength(int[] buffer, int count) {
        if (count == 0) {
            return EMPTY_TOKENS;
        }
        if (count == buffer.length) {
            return buffer;
        }
        int[] result = new int[count];
        System.arraycopy(buffer, 0, result, 0, count);
        return result;
    }
}
