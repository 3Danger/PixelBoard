package com.akshaykadam.pixelboard.extension.gigaam.engine;

import ai.onnxruntime.OrtException;

/**
 * Common adapter interface for local GigaAM ONNX ASR engines.
 * Implementations must never log recognized transcript text.
 */
public interface GigaAmAsrEngine extends AutoCloseable {
    String transcribe(float[] pcm16k) throws OrtException;

    @Override
    void close() throws OrtException;
}
