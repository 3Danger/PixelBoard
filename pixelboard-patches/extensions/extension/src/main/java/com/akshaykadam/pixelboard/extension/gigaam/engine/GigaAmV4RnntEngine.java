package com.akshaykadam.pixelboard.extension.gigaam.engine;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmVocabulary;
import com.akshaykadam.pixelboard.extension.gigaam.core.LogMelExtractor;
import com.akshaykadam.pixelboard.extension.gigaam.core.RnntTokenExtractor;

import java.io.File;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Local ONNX Runtime adapter for GigaAM v4 e2e RNN-T
 * ({@code rnnt_encoder.onnx} + fused {@code rnnt_advance.onnx}).
 * Never logs recognized transcript text.
 */
public final class GigaAmV4RnntEngine implements GigaAmAsrEngine {
    private static final String INPUT_AUDIO_SIGNAL = "audio_signal";
    private static final String INPUT_LENGTH = "length";
    private static final String OUTPUT_ENCODED_LEN = "encoded_len";
    private static final String OUTPUT_HEAD_OUTPUTS = "head_outputs";
    private static final String INPUT_PROJECTED = "projected";
    private static final String INPUT_LENGTHS = "lengths";

    private static final int MIN_INTRA_OP_THREADS = 1;
    private static final int MAX_INTRA_OP_THREADS = 4;
    private static final long[] LENGTH_SHAPE = {1L};

    private final OrtEnvironment environment;
    private final OrtSession encoder;
    private final OrtSession advance;
    private final GigaAmVocabulary vocabulary;
    private final LogMelExtractor featureExtractor = new LogMelExtractor();
    private boolean closed;

    public GigaAmV4RnntEngine(File modelsDir) throws IOException, OrtException {
        if (modelsDir == null) {
            throw new IllegalArgumentException("modelsDir must not be null");
        }
        File encoderFile = new File(modelsDir, GigaAmModelCatalog.RNNT_ENCODER.getName());
        File advanceFile = new File(modelsDir, GigaAmModelCatalog.RNNT_ADVANCE.getName());
        File vocabFile = new File(modelsDir, GigaAmModelCatalog.VOCAB.getName());

        this.vocabulary = GigaAmVocabulary.fromFile(vocabFile);
        this.environment = OrtEnvironment.getEnvironment();
        int intraOpThreads = resolveIntraOpThreads(Runtime.getRuntime().availableProcessors());
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(intraOpThreads);
            options.setInterOpNumThreads(1);
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            OrtSession loadedEncoder =
                    environment.createSession(encoderFile.getAbsolutePath(), options);
            OrtSession loadedAdvance =
                    openAdvanceOrCloseEncoder(environment, loadedEncoder, advanceFile, options);
            this.encoder = loadedEncoder;
            this.advance = loadedAdvance;
        }
    }

    @Override
    public synchronized String transcribe(float[] pcm16k) throws OrtException {
        if (closed) {
            throw new IllegalStateException("GigaAmV4RnntEngine is closed");
        }
        if (pcm16k == null || pcm16k.length < LogMelExtractor.WIN_LENGTH) {
            return "";
        }
        LogMelExtractor.LogMelFeatures features = featureExtractor.extract(pcm16k);
        int frames = features.getNumFrames();
        if (frames <= 0) {
            return "";
        }
        long[] signalShape = {1L, features.getNMels(), frames};
        float[] featureData = features.getData();
        FloatBuffer signalBuffer = FloatBuffer.wrap(featureData);
        LongBuffer lengthBuffer = LongBuffer.wrap(new long[]{frames});
        try (OnnxTensor signalTensor =
                OnnxTensor.createTensor(environment, signalBuffer, signalShape);
                OnnxTensor lengthTensor =
                        OnnxTensor.createTensor(environment, lengthBuffer, LENGTH_SHAPE)) {
            return runEncoderAndAdvance(signalTensor, lengthTensor);
        } finally {
            Arrays.fill(featureData, 0f);
        }
    }

    @Override
    public synchronized void close() throws OrtException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            encoder.close();
        } finally {
            advance.close();
        }
    }

    private String runEncoderAndAdvance(OnnxTensor signalTensor, OnnxTensor lengthTensor)
            throws OrtException {
        Map<String, OnnxTensor> encoderFeed = new HashMap<>(2);
        encoderFeed.put(INPUT_AUDIO_SIGNAL, signalTensor);
        encoderFeed.put(INPUT_LENGTH, lengthTensor);
        try (OrtSession.Result encoded = encoder.run(encoderFeed)) {
            long encodedLen = extractEncodedLength(
                    requireTensor(encoded, OUTPUT_ENCODED_LEN).getValue());
            if (encodedLen <= 0L) {
                return "";
            }
            OnnxTensor headTensor = requireTensor(encoded, OUTPUT_HEAD_OUTPUTS);
            return runAdvance(headTensor, encodedLen);
        }
    }

    private String runAdvance(OnnxTensor headTensor, long encodedLen) throws OrtException {
        LongBuffer lengthsBuffer = LongBuffer.wrap(new long[]{encodedLen});
        try (OnnxTensor lengthsTensor =
                OnnxTensor.createTensor(environment, lengthsBuffer, LENGTH_SHAPE)) {
            Map<String, OnnxTensor> advanceFeed = new HashMap<>(2);
            advanceFeed.put(INPUT_PROJECTED, headTensor);
            advanceFeed.put(INPUT_LENGTHS, lengthsTensor);
            try (OrtSession.Result result = advance.run(advanceFeed)) {
                OnnxTensor tokensTensor = requireTensorAt(result, 0);
                int[] tokens = RnntTokenExtractor.extractFromNestedOutput(
                        tokensTensor.getValue(), vocabulary.getBlankId());
                String transcript = vocabulary.renderRnnt(tokens);
                return transcript != null ? transcript : "";
            }
        }
    }

    static int resolveIntraOpThreads(int availableProcessors) {
        return Math.min(MAX_INTRA_OP_THREADS, Math.max(MIN_INTRA_OP_THREADS, availableProcessors / 2));
    }

    static long extractEncodedLength(Object rawValue) {
        Object candidate = rawValue;
        if (rawValue instanceof Object[]) {
            Object[] outer = (Object[]) rawValue;
            if (outer.length == 0) {
                return 0L;
            }
            candidate = outer[0];
        }
        if (candidate instanceof long[]) {
            long[] values = (long[]) candidate;
            return values.length > 0 ? values[0] : 0L;
        }
        if (candidate instanceof int[]) {
            int[] values = (int[]) candidate;
            return values.length > 0 ? values[0] : 0L;
        }
        if (candidate instanceof Number) {
            return ((Number) candidate).longValue();
        }
        throw new IllegalArgumentException("Unexpected encoded_len tensor type");
    }

    private static OrtSession openAdvanceOrCloseEncoder(
            OrtEnvironment environment,
            OrtSession encoderSession,
            File advanceFile,
            OrtSession.SessionOptions options) throws OrtException {
        Throwable primaryError = null;
        try {
            return environment.createSession(advanceFile.getAbsolutePath(), options);
        } catch (Throwable t) {
            primaryError = t;
            throw t;
        } finally {
            if (primaryError != null) {
                try {
                    encoderSession.close();
                } catch (Throwable closeError) {
                    primaryError.addSuppressed(closeError);
                }
            }
        }
    }

    static int clampEncodedLength(long encodedLen, int maxFrames) {
        if (maxFrames <= 0 || encodedLen <= 0L) {
            return 0;
        }
        return encodedLen >= maxFrames ? maxFrames : (int) encodedLen;
    }

    static OnnxTensor requireTensor(OrtSession.Result result, String name) {
        Optional<OnnxValue> optional = result.get(name);
        OnnxValue value = optional.orElse(null);
        if (!(value instanceof OnnxTensor)) {
            throw new IllegalArgumentException(
                    "ONNX output tensor '" + name + "' is missing or not a tensor");
        }
        return (OnnxTensor) value;
    }

    private static OnnxTensor requireTensorAt(OrtSession.Result result, int index) {
        if (index < 0 || index >= result.size()) {
            throw new IllegalArgumentException(
                    "ONNX output tensor at index " + index
                            + " is missing (output count=" + result.size() + ")");
        }
        OnnxValue value = result.get(index);
        if (!(value instanceof OnnxTensor)) {
            throw new IllegalArgumentException("ONNX output at index " + index + " is not a tensor");
        }
        return (OnnxTensor) value;
    }
}
