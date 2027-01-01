package com.akshaykadam.pixelboard.extension.gigaam.engine;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import ai.onnxruntime.ValueInfo;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmVocabulary;
import com.akshaykadam.pixelboard.extension.gigaam.core.LogMelExtractor;

import java.io.File;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Local ONNX Runtime adapter for split GigaAM RNN-T models (encoder + decoder + joint),
 * supporting v2, v3, v4, and multilingual-v2 profiles (INT8/FP16/FP32, raw/e2e).
 * Greedy transducer decoding matches {@code istupakov/onnx-asr} {@code GigaamV2Rnnt} and
 * {@code GigaamMultilingualV2Rnnt}. Never logs recognized transcript text.
 */
public final class GigaAmSplitRnntEngine implements GigaAmAsrEngine {
    private static final String INPUT_AUDIO_SIGNAL = "audio_signal";
    private static final String INPUT_LENGTH = "length";
    private static final String INPUT_LANGUAGE_VECTOR = "language_vector";
    private static final String OUTPUT_ENCODED = "encoded";
    private static final String OUTPUT_ENCODED_LEN = "encoded_len";

    private static final String INPUT_DEC_X = "x";
    private static final String INPUT_DEC_H = "h.1";
    private static final String INPUT_DEC_C = "c.1";
    private static final String OUTPUT_DEC = "dec";
    private static final String OUTPUT_DEC_H = "h";
    private static final String OUTPUT_DEC_C = "c";

    private static final String INPUT_JOINT_ENC = "enc";
    private static final String INPUT_JOINT_DEC = "dec";
    private static final String OUTPUT_JOINT = "joint";

    private static final int DEFAULT_DECODER_LAYERS = 1;
    private static final int DEFAULT_DECODER_HIDDEN = 320;
    private static final int DEFAULT_MAX_TOKENS_PER_STEP = 3;
    private static final int LANGUAGE_VECTOR_SIZE = 32;
    private static final long[] LENGTH_SHAPE = {1L};
    private static final long[] TOKEN_SHAPE = {1L, 1L};
    private static final long[] LANGUAGE_VECTOR_SHAPE = {1L, LANGUAGE_VECTOR_SIZE};

    private final OrtEnvironment environment;
    private final OrtSession encoder;
    private final OrtSession decoder;
    private final OrtSession joint;
    private final GigaAmVocabulary vocabulary;
    private final LogMelExtractor featureExtractor;
    private final int maxTokensPerStep;
    private final boolean passLanguageVector;
    private final boolean decoderInputInt32;
    private final int decoderLayers;
    private final int decoderHidden;
    private boolean closed;

    public GigaAmSplitRnntEngine(File modelsDir, GigaAmModelCatalog.ModelProfile profile)
            throws IOException, OrtException {
        if (modelsDir == null) {
            throw new IllegalArgumentException("modelsDir must not be null");
        }
        if (profile == null) {
            throw new IllegalArgumentException("profile must not be null");
        }
        String decoderFileName = profile.getDecoderFileName();
        String jointFileName = profile.getJointFileName();
        if (decoderFileName == null || decoderFileName.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "RNN-T decoder file name is missing for profile: " + profile.getId());
        }
        if (jointFileName == null || jointFileName.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "RNN-T joint file name is missing for profile: " + profile.getId());
        }

        File encoderFile = new File(modelsDir, profile.getEncoderFileName());
        File decoderFile = new File(modelsDir, decoderFileName);
        File jointFile = new File(modelsDir, jointFileName);
        File vocabFile = new File(modelsDir, profile.getVocabFileName());

        this.vocabulary = GigaAmVocabulary.fromFile(vocabFile);
        this.featureExtractor = new LogMelExtractor(profile.getPreprocessorKind());
        this.maxTokensPerStep = profile.getMaxTokensPerStep() > 0
                ? profile.getMaxTokensPerStep()
                : DEFAULT_MAX_TOKENS_PER_STEP;
        this.environment = OrtEnvironment.getEnvironment();

        int intraOpThreads =
                GigaAmV4RnntEngine.resolveIntraOpThreads(Runtime.getRuntime().availableProcessors());
        OrtSession loadedEncoder = null;
        OrtSession loadedDecoder = null;
        OrtSession loadedJoint = null;
        Throwable primaryError = null;
        try {
            try (OrtSession.SessionOptions encoderOptions = createSessionOptions(intraOpThreads)) {
                loadedEncoder = environment.createSession(
                        encoderFile.getAbsolutePath(), encoderOptions);
            }
            try (OrtSession.SessionOptions stepOptions = createSessionOptions(1)) {
                loadedDecoder = environment.createSession(
                        decoderFile.getAbsolutePath(), stepOptions);
                loadedJoint = environment.createSession(
                        jointFile.getAbsolutePath(), stepOptions);
            }
            this.passLanguageVector = profile.isRequiresLanguageVector()
                    || loadedEncoder.getInputNames().contains(INPUT_LANGUAGE_VECTOR);
            Map<String, NodeInfo> decoderInputs = loadedDecoder.getInputInfo();
            this.decoderInputInt32 = isInt32Input(decoderInputs.get(INPUT_DEC_X));
            int[] stateDims = resolveDecoderStateDims(decoderInputs.get(INPUT_DEC_H));
            this.decoderLayers = stateDims[0];
            this.decoderHidden = stateDims[1];
            this.encoder = loadedEncoder;
            this.decoder = loadedDecoder;
            this.joint = loadedJoint;
        } catch (Throwable t) {
            primaryError = t;
            throw t;
        } finally {
            if (primaryError != null) {
                closeQuietly(loadedJoint, primaryError);
                closeQuietly(loadedDecoder, primaryError);
                closeQuietly(loadedEncoder, primaryError);
            }
        }
    }

    @Override
    public synchronized String transcribe(float[] pcm16k) throws OrtException {
        if (closed) {
            throw new IllegalStateException("GigaAmSplitRnntEngine is closed");
        }
        if (pcm16k == null || pcm16k.length < featureExtractor.minSamples()) {
            return "";
        }
        LogMelExtractor.LogMelFeatures features = featureExtractor.extract(pcm16k);
        int frames = features.getNumFrames();
        if (frames <= 0) {
            return "";
        }

        EncodedOutput encodedOutput;
        long[] signalShape = {1L, features.getNMels(), frames};
        float[] featureData = features.getData();
        FloatBuffer signalBuffer = FloatBuffer.wrap(featureData);
        LongBuffer lengthBuffer = LongBuffer.wrap(new long[]{frames});
        try (OnnxTensor signalTensor =
                OnnxTensor.createTensor(environment, signalBuffer, signalShape);
                OnnxTensor lengthTensor =
                        OnnxTensor.createTensor(environment, lengthBuffer, LENGTH_SHAPE)) {
            encodedOutput = runEncoder(signalTensor, lengthTensor);
        } finally {
            Arrays.fill(featureData, 0f);
        }

        if (encodedOutput.validFrames <= 0) {
            return "";
        }
        List<Integer> emittedTokens = greedyDecode(encodedOutput);
        String transcript = vocabulary.renderRnnt(emittedTokens);
        return transcript != null ? transcript : "";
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
            try {
                decoder.close();
            } finally {
                joint.close();
            }
        }
    }

    private EncodedOutput runEncoder(OnnxTensor signalTensor, OnnxTensor lengthTensor)
            throws OrtException {
        Map<String, OnnxTensor> feed = new HashMap<>(passLanguageVector ? 3 : 2);
        feed.put(INPUT_AUDIO_SIGNAL, signalTensor);
        feed.put(INPUT_LENGTH, lengthTensor);
        OnnxTensor languageVectorTensor = null;
        try {
            if (passLanguageVector) {
                float[] languageVec = new float[LANGUAGE_VECTOR_SIZE];
                languageVec[0] = 1.0f;
                languageVectorTensor = OnnxTensor.createTensor(
                        environment, FloatBuffer.wrap(languageVec), LANGUAGE_VECTOR_SHAPE);
                feed.put(INPUT_LANGUAGE_VECTOR, languageVectorTensor);
            }
            try (OrtSession.Result result = encoder.run(feed)) {
                long rawEncodedLen = GigaAmV4RnntEngine.extractEncodedLength(
                        GigaAmV4RnntEngine.requireTensor(result, OUTPUT_ENCODED_LEN).getValue());
                OnnxTensor encodedTensor =
                        GigaAmV4RnntEngine.requireTensor(result, OUTPUT_ENCODED);
                long[] shape = encodedTensor.getInfo().getShape();
                if (shape.length != 3 || shape[0] != 1L || shape[1] <= 0L || shape[2] < 0L) {
                    throw new IllegalArgumentException(
                            "Unexpected RNN-T encoded shape: " + Arrays.toString(shape));
                }
                if (shape[1] > Integer.MAX_VALUE || shape[2] > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException(
                            "RNN-T encoded dimensions exceed int range: " + Arrays.toString(shape));
                }
                int encDim = (int) shape[1];
                int encFrames = (int) shape[2];
                int validFrames = GigaAmV4RnntEngine.clampEncodedLength(rawEncodedLen, encFrames);
                if (validFrames <= 0) {
                    return EncodedOutput.EMPTY;
                }
                FloatBuffer buffer = encodedTensor.getFloatBuffer();
                if (buffer == null) {
                    throw new IllegalArgumentException(
                            "RNN-T encoded tensor is not a float tensor");
                }
                long totalElements = (long) encDim * encFrames;
                if (totalElements > Integer.MAX_VALUE || buffer.remaining() < totalElements) {
                    throw new IllegalArgumentException(
                            "RNN-T encoded buffer too small: remaining=" + buffer.remaining()
                                    + ", required=" + totalElements);
                }
                float[] data = new float[(int) totalElements];
                int pos = buffer.position();
                for (int i = 0; i < data.length; i++) {
                    data[i] = buffer.get(pos + i);
                }
                return new EncodedOutput(data, encDim, encFrames, validFrames);
            }
        } finally {
            if (languageVectorTensor != null) {
                languageVectorTensor.close();
            }
        }
    }

    private List<Integer> greedyDecode(EncodedOutput encoded) throws OrtException {
        int blankId = vocabulary.getBlankId();
        int encDim = encoded.encDim;
        int encFrames = encoded.encFrames;
        int validFrames = encoded.validFrames;
        float[] encodedData = encoded.data;

        int stateSize = decoderLayers * decoderHidden;
        float[] h = new float[stateSize];
        float[] c = new float[stateSize];
        float[] nextH = new float[stateSize];
        float[] nextC = new float[stateSize];
        float[] cachedDec = new float[decoderHidden];
        float[] encFrame = new float[encDim];

        long[] stateShape = {decoderLayers, 1L, decoderHidden};
        long[] encFrameShape = {1L, encDim, 1L};
        long[] decForJointShape = {1L, decoderHidden, 1L};

        int lastToken = blankId;
        boolean needDecoderRun = true;
        List<Integer> emittedTokens = new ArrayList<>();

        for (int t = 0; t < validFrames; t++) {
            for (int d = 0; d < encDim; d++) {
                encFrame[d] = encodedData[d * encFrames + t];
            }
            try (OnnxTensor encFrameTensor = OnnxTensor.createTensor(
                    environment, FloatBuffer.wrap(encFrame), encFrameShape)) {
                int emitted = 0;
                while (emitted < maxTokensPerStep) {
                    if (needDecoderRun) {
                        runDecoder(lastToken, h, c, stateShape, cachedDec, nextH, nextC);
                        needDecoderRun = false;
                    }
                    int bestToken = runJointArgmax(encFrameTensor, cachedDec, decForJointShape);
                    if (bestToken == blankId) {
                        break;
                    }
                    emittedTokens.add(Integer.valueOf(bestToken));
                    float[] tmpH = h;
                    h = nextH;
                    nextH = tmpH;
                    float[] tmpC = c;
                    c = nextC;
                    nextC = tmpC;
                    lastToken = bestToken;
                    needDecoderRun = true;
                    emitted++;
                }
            }
        }
        return emittedTokens;
    }

    private void runDecoder(
            int tokenId,
            float[] h,
            float[] c,
            long[] stateShape,
            float[] outDec,
            float[] outH,
            float[] outC
    ) throws OrtException {
        try (OnnxTensor xTensor = createTokenTensor(tokenId);
                OnnxTensor hTensor = OnnxTensor.createTensor(
                        environment, FloatBuffer.wrap(h), stateShape);
                OnnxTensor cTensor = OnnxTensor.createTensor(
                        environment, FloatBuffer.wrap(c), stateShape)) {
            Map<String, OnnxTensor> feed = new HashMap<>(3);
            feed.put(INPUT_DEC_X, xTensor);
            feed.put(INPUT_DEC_H, hTensor);
            feed.put(INPUT_DEC_C, cTensor);
            try (OrtSession.Result result = decoder.run(feed)) {
                copyFloats(GigaAmV4RnntEngine.requireTensor(result, OUTPUT_DEC), outDec, OUTPUT_DEC);
                copyFloats(GigaAmV4RnntEngine.requireTensor(result, OUTPUT_DEC_H), outH, OUTPUT_DEC_H);
                copyFloats(GigaAmV4RnntEngine.requireTensor(result, OUTPUT_DEC_C), outC, OUTPUT_DEC_C);
            }
        }
    }

    private int runJointArgmax(
            OnnxTensor encFrameTensor,
            float[] cachedDec,
            long[] decForJointShape
    ) throws OrtException {
        try (OnnxTensor decTensor = OnnxTensor.createTensor(
                environment, FloatBuffer.wrap(cachedDec), decForJointShape)) {
            Map<String, OnnxTensor> feed = new HashMap<>(2);
            feed.put(INPUT_JOINT_ENC, encFrameTensor);
            feed.put(INPUT_JOINT_DEC, decTensor);
            try (OrtSession.Result result = joint.run(feed)) {
                OnnxTensor jointTensor = GigaAmV4RnntEngine.requireTensor(result, OUTPUT_JOINT);
                FloatBuffer logits = jointTensor.getFloatBuffer();
                if (logits == null) {
                    throw new IllegalArgumentException(
                            "RNN-T joint output tensor is not a float tensor");
                }
                return GigaAmCtcEngine.argmax(logits, logits.position(), logits.remaining());
            }
        }
    }

    private OnnxTensor createTokenTensor(int tokenId) throws OrtException {
        if (decoderInputInt32) {
            return OnnxTensor.createTensor(
                    environment, IntBuffer.wrap(new int[]{tokenId}), TOKEN_SHAPE);
        }
        return OnnxTensor.createTensor(
                environment, LongBuffer.wrap(new long[]{tokenId}), TOKEN_SHAPE);
    }

    private static OrtSession.SessionOptions createSessionOptions(int intraOpThreads)
            throws OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(intraOpThreads);
        options.setInterOpNumThreads(1);
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
        return options;
    }

    private static boolean isInt32Input(NodeInfo nodeInfo) {
        if (nodeInfo == null) {
            return false;
        }
        ValueInfo info = nodeInfo.getInfo();
        if (info instanceof TensorInfo) {
            return ((TensorInfo) info).type == OnnxJavaType.INT32;
        }
        return false;
    }

    static int[] resolveDecoderStateDims(NodeInfo hInfo) {
        int layers = DEFAULT_DECODER_LAYERS;
        int hidden = DEFAULT_DECODER_HIDDEN;
        if (hInfo != null && hInfo.getInfo() instanceof TensorInfo) {
            long[] shape = ((TensorInfo) hInfo.getInfo()).getShape();
            if (shape.length == 3) {
                if (shape[0] > 0L && shape[0] <= Integer.MAX_VALUE) {
                    layers = (int) shape[0];
                }
                if (shape[2] > 0L && shape[2] <= Integer.MAX_VALUE) {
                    hidden = (int) shape[2];
                }
            }
        }
        return new int[]{layers, hidden};
    }

    private static void copyFloats(OnnxTensor tensor, float[] dst, String name) {
        FloatBuffer buffer = tensor.getFloatBuffer();
        if (buffer == null) {
            throw new IllegalArgumentException(
                    "ONNX output tensor '" + name + "' is not a float tensor");
        }
        if (buffer.remaining() != dst.length) {
            throw new IllegalArgumentException(
                    "ONNX output tensor '" + name + "' element count mismatch: expected "
                            + dst.length + ", got " + buffer.remaining());
        }
        int pos = buffer.position();
        for (int i = 0; i < dst.length; i++) {
            dst[i] = buffer.get(pos + i);
        }
    }

    private static void closeQuietly(OrtSession session, Throwable primaryError) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (Throwable closeError) {
            primaryError.addSuppressed(closeError);
        }
    }

    private static final class EncodedOutput {
        private static final EncodedOutput EMPTY = new EncodedOutput(new float[0], 0, 0, 0);

        private final float[] data;
        private final int encDim;
        private final int encFrames;
        private final int validFrames;

        EncodedOutput(float[] data, int encDim, int encFrames, int validFrames) {
            this.data = data;
            this.encDim = encDim;
            this.encFrames = encFrames;
            this.validFrames = validFrames;
        }
    }
}
