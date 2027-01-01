package com.akshaykadam.pixelboard.extension.gigaam.engine;

import android.os.IBinder;

/**
 * Shared Binder protocol constants for the isolated {@code :gigaam} inference process.
 *
 * <p>Transaction formats:
 * <ul>
 *   <li>{@link #TX_PREWARM}: request {@code (token, String modelsDirPath)};
 *       reply {@code (noException)}.</li>
 *   <li>{@link #TX_EVALUATE_VAD}: request {@code (token, long requestId, String modelsDirPath,
 *       float[] frame512, int resetFirst)}; reply {@code (noException, int status,
 *       float prob | String error)}.</li>
 *   <li>{@link #TX_TRANSCRIBE}: request {@code (token, long requestId, String modelsDirPath,
 *       int sampleCount, int transportMode, payload)}; reply {@code (noException, int status,
 *       String transcript | String error)}.</li>
 *   <li>{@link #TX_ON_IME_HIDDEN}: request {@code (token, int idleUnloadMinutes)};
 *       reply {@code (noException)}.</li>
 *   <li>{@link #TX_ON_TRIM_MEMORY}: request {@code (token)}; reply {@code (noException)}.</li>
 *   <li>{@link #TX_UNLOAD_ALL_SYNC}: request {@code (token)}; reply {@code (noException)}.</li>
 *   <li>{@link #TX_SET_DELETING}: request {@code (token, int deleting)};
 *       reply {@code (noException)}.</li>
 *   <li>{@link #TX_CANCEL}: oneway request {@code (token, long requestId)} ({@code 0L} cancels
 *       all active requests).</li>
 * </ul>
 */
public final class GigaAmInferenceProtocol {
    public static final String DESCRIPTOR =
            "com.akshaykadam.pixelboard.extension.gigaam.IGigaAmInference";

    public static final int TX_PREWARM = IBinder.FIRST_CALL_TRANSACTION + 1;
    public static final int TX_EVALUATE_VAD = IBinder.FIRST_CALL_TRANSACTION + 2;
    public static final int TX_TRANSCRIBE = IBinder.FIRST_CALL_TRANSACTION + 3;
    public static final int TX_ON_IME_HIDDEN = IBinder.FIRST_CALL_TRANSACTION + 4;
    public static final int TX_ON_TRIM_MEMORY = IBinder.FIRST_CALL_TRANSACTION + 5;
    public static final int TX_UNLOAD_ALL_SYNC = IBinder.FIRST_CALL_TRANSACTION + 6;
    public static final int TX_SET_DELETING = IBinder.FIRST_CALL_TRANSACTION + 7;
    public static final int TX_CANCEL = IBinder.FIRST_CALL_TRANSACTION + 8;

    public static final int STATUS_OK = 0;
    public static final int STATUS_ERROR = 1;
    public static final int STATUS_CANCELLED = 2;

    public static final int TRANSPORT_INLINE = 0;
    public static final int TRANSPORT_SHARED_MEMORY = 1;
    public static final int TRANSPORT_PIPE = 2;

    public static final int MAX_INLINE_FLOATS = 32_768;
    public static final int MAX_SAMPLES = 16_000 * 60;

    private GigaAmInferenceProtocol() {
    }
}
