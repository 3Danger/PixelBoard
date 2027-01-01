package com.akshaykadam.pixelboard.extension.gigaam.engine;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.File;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Local ONNX Runtime adapter for Silero VAD v5 ({@code silero_vad_16k_op15.onnx},
 * 16 kHz mono, 512-sample frame hop, 64-sample trailing context).
 */
public final class SileroVadEngine implements AutoCloseable {
    public static final int VAD_CONTEXT_SIZE = 64;
    public static final int VAD_FRAME_SIZE = 512;
    public static final int VAD_INPUT_SIZE = VAD_CONTEXT_SIZE + VAD_FRAME_SIZE;
    public static final long VAD_SAMPLE_RATE = 16_000L;
    public static final int VAD_STATE_LAYERS = 2;
    public static final int VAD_STATE_BATCH = 1;
    public static final int VAD_STATE_HIDDEN = 128;
    public static final int VAD_STATE_SIZE = VAD_STATE_LAYERS * VAD_STATE_BATCH * VAD_STATE_HIDDEN;

    private static final String INPUT_AUDIO = "input";
    private static final String INPUT_STATE = "state";
    private static final String INPUT_SAMPLE_RATE = "sr";
    private static final String OUTPUT_PROBABILITY = "output";
    private static final String OUTPUT_STATE = "stateN";

    private static final long[] INPUT_SHAPE = {1L, VAD_INPUT_SIZE};
    private static final long[] STATE_SHAPE = {
            VAD_STATE_LAYERS,
            VAD_STATE_BATCH,
            VAD_STATE_HIDDEN
    };
    private static final long[] SCALAR_SHAPE = new long[0];

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final float[] context = new float[VAD_CONTEXT_SIZE];
    private final float[] state = new float[VAD_STATE_SIZE];
    private final float[] nextState = new float[VAD_STATE_SIZE];
    private final float[] inputBuffer = new float[VAD_INPUT_SIZE];
    private final long[] sampleRateData = {VAD_SAMPLE_RATE};
    private boolean closed;

    public SileroVadEngine(File modelFile) throws OrtException {
        if (modelFile == null) {
            throw new IllegalArgumentException("VAD modelFile must not be null");
        }
        this.environment = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            this.session = environment.createSession(modelFile.getAbsolutePath(), options);
        }
    }

    public synchronized float speechProbability(float[] frame512) throws OrtException {
        if (closed) {
            throw new IllegalStateException("SileroVadEngine is closed");
        }
        if (frame512 == null || frame512.length != VAD_FRAME_SIZE) {
            int length = frame512 == null ? -1 : frame512.length;
            throw new IllegalArgumentException(
                    "Expected " + VAD_FRAME_SIZE + " samples, got " + length);
        }
        System.arraycopy(context, 0, inputBuffer, 0, VAD_CONTEXT_SIZE);
        System.arraycopy(frame512, 0, inputBuffer, VAD_CONTEXT_SIZE, VAD_FRAME_SIZE);

        try (OnnxTensor inputTensor = OnnxTensor.createTensor(
                environment, FloatBuffer.wrap(inputBuffer), INPUT_SHAPE);
                OnnxTensor stateTensor = OnnxTensor.createTensor(
                        environment, FloatBuffer.wrap(state), STATE_SHAPE);
                OnnxTensor sampleRateTensor = OnnxTensor.createTensor(
                        environment, LongBuffer.wrap(sampleRateData), SCALAR_SHAPE)) {
            Map<String, OnnxTensor> feed = new HashMap<>(3);
            feed.put(INPUT_AUDIO, inputTensor);
            feed.put(INPUT_STATE, stateTensor);
            feed.put(INPUT_SAMPLE_RATE, sampleRateTensor);
            try (OrtSession.Result result = session.run(feed)) {
                OnnxTensor probTensor = requireTensor(result, OUTPUT_PROBABILITY);
                OnnxTensor stateOutTensor = requireTensor(result, OUTPUT_STATE);
                float probability = extractProbability(probTensor.getValue());
                extractState(stateOutTensor.getValue(), nextState);
                System.arraycopy(nextState, 0, state, 0, VAD_STATE_SIZE);
                System.arraycopy(
                        frame512,
                        VAD_FRAME_SIZE - VAD_CONTEXT_SIZE,
                        context,
                        0,
                        VAD_CONTEXT_SIZE);
                return probability;
            }
        }
    }

    public synchronized void reset() {
        Arrays.fill(context, 0f);
        Arrays.fill(state, 0f);
        Arrays.fill(nextState, 0f);
        Arrays.fill(inputBuffer, 0f);
    }

    @Override
    public synchronized void close() throws OrtException {
        if (closed) {
            return;
        }
        closed = true;
        reset();
        session.close();
    }

    private static OnnxTensor requireTensor(OrtSession.Result result, String name) {
        Optional<OnnxValue> optional = result.get(name);
        OnnxValue value = optional.orElse(null);
        if (!(value instanceof OnnxTensor)) {
            throw new IllegalArgumentException(
                    "ONNX output tensor '" + name + "' is missing or not a tensor");
        }
        return (OnnxTensor) value;
    }

    static float extractProbability(Object rawValue) {
        float scalar;
        if (rawValue instanceof Object[]) {
            Object[] outer = (Object[]) rawValue;
            if (outer.length == 0 || !(outer[0] instanceof float[])) {
                throw new IllegalArgumentException("Expected FloatArray row in VAD output tensor");
            }
            float[] row = (float[]) outer[0];
            if (row.length == 0) {
                throw new IllegalArgumentException("VAD output tensor row is empty");
            }
            scalar = row[0];
        } else if (rawValue instanceof float[]) {
            float[] array = (float[]) rawValue;
            if (array.length == 0) {
                throw new IllegalArgumentException("VAD output tensor is empty");
            }
            scalar = array[0];
        } else if (rawValue instanceof Number) {
            scalar = ((Number) rawValue).floatValue();
        } else {
            throw new IllegalArgumentException("Unexpected VAD output tensor type");
        }
        if (Float.isNaN(scalar)) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, scalar));
    }

    static void extractState(Object rawValue, float[] target256) {
        if (target256.length != VAD_STATE_SIZE) {
            throw new IllegalArgumentException(
                    "VAD state buffer must have size " + VAD_STATE_SIZE
                            + ", got " + target256.length);
        }
        if (!(rawValue instanceof Object[])) {
            throw new IllegalArgumentException("Expected 3D VAD stateN tensor");
        }
        Object[] layers = (Object[]) rawValue;
        if (layers.length != VAD_STATE_LAYERS) {
            throw new IllegalArgumentException(
                    "Expected VAD stateN dim0=" + VAD_STATE_LAYERS + ", got " + layers.length);
        }
        float[][] extracted = new float[VAD_STATE_LAYERS][];
        for (int layer = 0; layer < VAD_STATE_LAYERS; layer++) {
            if (!(layers[layer] instanceof Object[])) {
                throw new IllegalArgumentException(
                        "Expected batch array at VAD stateN[" + layer + "]");
            }
            Object[] batch = (Object[]) layers[layer];
            if (batch.length != VAD_STATE_BATCH) {
                throw new IllegalArgumentException(
                        "Expected VAD stateN dim1=" + VAD_STATE_BATCH
                                + " at layer " + layer + ", got " + batch.length);
            }
            if (!(batch[0] instanceof float[])) {
                throw new IllegalArgumentException(
                        "Expected float[] at VAD stateN[" + layer + "][0]");
            }
            float[] hidden = (float[]) batch[0];
            if (hidden.length != VAD_STATE_HIDDEN) {
                throw new IllegalArgumentException(
                        "Expected VAD stateN dim2=" + VAD_STATE_HIDDEN
                                + " at layer " + layer + ", got " + hidden.length);
            }
            extracted[layer] = hidden;
        }
        System.arraycopy(extracted[0], 0, target256, 0, VAD_STATE_HIDDEN);
        System.arraycopy(extracted[1], 0, target256, VAD_STATE_HIDDEN, VAD_STATE_HIDDEN);
    }
}
