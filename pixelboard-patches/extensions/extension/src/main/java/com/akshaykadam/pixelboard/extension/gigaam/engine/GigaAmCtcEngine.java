package com.akshaykadam.pixelboard.extension.gigaam.engine;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmVocabulary;
import com.akshaykadam.pixelboard.extension.gigaam.core.LogMelExtractor;

import java.io.File;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Local ONNX Runtime adapter for GigaAM CTC models ({@code CTC_SINGLE} and {@code CTC_DUAL_HEAD}).
 * Never logs recognized transcript text.
 */
public final class GigaAmCtcEngine implements GigaAmAsrEngine {
    private static final String INPUT_FEATURES = "features";
    private static final String INPUT_FEATURE_LENGTHS = "feature_lengths";
    private static final String OUTPUT_ENCODED_LENGTHS = "encoded_lengths";
    private static final long[] LENGTH_SHAPE = {1L};

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final GigaAmVocabulary vocabulary;
    private final LogMelExtractor featureExtractor;
    private final String ctcOutputName;
    private final boolean hasEncodedLengthsOutput;
    private final Set<String> requestedOutputs;
    private boolean closed;

    public GigaAmCtcEngine(File modelsDir, GigaAmModelCatalog.ModelProfile profile)
            throws IOException, OrtException {
        if (modelsDir == null) {
            throw new IllegalArgumentException("modelsDir must not be null");
        }
        if (profile == null) {
            throw new IllegalArgumentException("profile must not be null");
        }
        String outputName = profile.getCtcOutputName();
        if (outputName == null || outputName.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "CTC output name is missing for profile: " + profile.getId());
        }

        File modelFile = new File(modelsDir, profile.getEncoderFileName());
        File vocabFile = new File(modelsDir, profile.getVocabFileName());

        this.vocabulary = GigaAmVocabulary.fromFile(vocabFile);
        this.featureExtractor = new LogMelExtractor(profile.getPreprocessorKind());
        this.ctcOutputName = outputName;
        this.environment = OrtEnvironment.getEnvironment();

        int intraOpThreads =
                GigaAmV4RnntEngine.resolveIntraOpThreads(Runtime.getRuntime().availableProcessors());
        OrtSession loadedSession;
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(intraOpThreads);
            options.setInterOpNumThreads(1);
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            loadedSession = environment.createSession(modelFile.getAbsolutePath(), options);
        }

        Throwable setupError = null;
        try {
            Set<String> outputNames = loadedSession.getOutputNames();
            if (!outputNames.contains(outputName)) {
                throw new IllegalArgumentException(
                        "CTC output '" + outputName + "' not found in model for profile: "
                                + profile.getId());
            }
            this.hasEncodedLengthsOutput = outputNames.contains(OUTPUT_ENCODED_LENGTHS);
            Set<String> outputs = new LinkedHashSet<>(2);
            outputs.add(outputName);
            if (hasEncodedLengthsOutput) {
                outputs.add(OUTPUT_ENCODED_LENGTHS);
            }
            this.requestedOutputs = Collections.unmodifiableSet(outputs);
            this.session = loadedSession;
        } catch (Throwable t) {
            setupError = t;
            throw t;
        } finally {
            if (setupError != null) {
                try {
                    loadedSession.close();
                } catch (Throwable closeError) {
                    setupError.addSuppressed(closeError);
                }
            }
        }
    }

    @Override
    public synchronized String transcribe(float[] pcm16k) throws OrtException {
        if (closed) {
            throw new IllegalStateException("GigaAmCtcEngine is closed");
        }
        if (pcm16k == null || pcm16k.length < featureExtractor.minSamples()) {
            return "";
        }
        LogMelExtractor.LogMelFeatures features = featureExtractor.extract(pcm16k);
        int frames = features.getNumFrames();
        if (frames <= 0) {
            return "";
        }
        long[] featuresShape = {1L, features.getNMels(), frames};
        float[] featureData = features.getData();
        FloatBuffer featureBuffer = FloatBuffer.wrap(featureData);
        LongBuffer lengthBuffer = LongBuffer.wrap(new long[]{frames});
        try (OnnxTensor featuresTensor =
                OnnxTensor.createTensor(environment, featureBuffer, featuresShape);
                OnnxTensor lengthsTensor =
                        OnnxTensor.createTensor(environment, lengthBuffer, LENGTH_SHAPE)) {
            return runCtc(featuresTensor, lengthsTensor, frames);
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
        session.close();
    }

    private String runCtc(OnnxTensor featuresTensor, OnnxTensor lengthsTensor, int featureFrames)
            throws OrtException {
        Map<String, OnnxTensor> feed = new HashMap<>(2);
        feed.put(INPUT_FEATURES, featuresTensor);
        feed.put(INPUT_FEATURE_LENGTHS, lengthsTensor);
        try (OrtSession.Result result = session.run(feed, requestedOutputs)) {
            OnnxTensor logProbsTensor = GigaAmV4RnntEngine.requireTensor(result, ctcOutputName);
            long[] shape = logProbsTensor.getInfo().getShape();
            if (shape.length != 3 || shape[0] != 1L || shape[1] < 0L || shape[2] <= 0L) {
                throw new IllegalArgumentException(
                        "Unexpected CTC log_probs shape: " + Arrays.toString(shape));
            }
            if (shape[1] > Integer.MAX_VALUE || shape[2] > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(
                        "CTC log_probs dimensions exceed int range: " + Arrays.toString(shape));
            }
            int logProbsFrames = (int) shape[1];
            int vocabSize = (int) shape[2];
            long rawValidFrames = hasEncodedLengthsOutput
                    ? GigaAmV4RnntEngine.extractEncodedLength(
                            GigaAmV4RnntEngine.requireTensor(result, OUTPUT_ENCODED_LENGTHS)
                                    .getValue())
                    : computeFallbackEncodedLength(featureFrames);
            int validFrames = GigaAmV4RnntEngine.clampEncodedLength(rawValidFrames, logProbsFrames);
            if (validFrames <= 0) {
                return "";
            }
            FloatBuffer buffer = logProbsTensor.getFloatBuffer();
            if (buffer == null) {
                throw new IllegalArgumentException("CTC log_probs tensor is not a float tensor");
            }
            long required = (long) validFrames * vocabSize;
            if (buffer.remaining() < required) {
                throw new IllegalArgumentException(
                        "CTC log_probs buffer too small: remaining=" + buffer.remaining()
                                + ", required=" + required);
            }
            int baseOffset = buffer.position();
            int[] frameTokens = new int[validFrames];
            for (int t = 0; t < validFrames; t++) {
                frameTokens[t] = argmax(buffer, baseOffset + t * vocabSize, vocabSize);
            }
            String transcript = vocabulary.renderCtc(frameTokens);
            return transcript != null ? transcript : "";
        }
    }

    static int computeFallbackEncodedLength(int featureFrames) {
        if (featureFrames <= 0) {
            return 0;
        }
        return (featureFrames - 1) / 4 + 1;
    }

    static int argmax(FloatBuffer buffer, int offset, int length) {
        if (length <= 0) {
            throw new IllegalArgumentException("Cannot compute argmax of empty slice");
        }
        int bestIndex = 0;
        float bestValue = buffer.get(offset);
        for (int i = 1; i < length; i++) {
            float value = buffer.get(offset + i);
            if (value > bestValue || (Float.isNaN(bestValue) && !Float.isNaN(value))) {
                bestValue = value;
                bestIndex = i;
            }
        }
        return bestIndex;
    }
}
