package com.akshaykadam.pixelboard.extension.gigaam.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Pure JVM JUnit 4 tests (no Robolectric, no Android dependencies) for GigaAM v4 core DSP,
 * vocabulary/RNN-T token extraction, streaming VAD windowing, catalog, and verifier.
 */
public final class GigaAmCoreTest {
    private static final double FFT_DOUBLE_TOLERANCE = 1e-11;
    private static final double FFT_FLOAT_TOLERANCE = 1e-5;
    private static final double SAMPLE_RATE = 16_000.0;
    private static final float SILENCE_LOG_FLOOR = (float) Math.log(1e-9);

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    // ---- GigaAmModelCatalog ----

    @Test
    public void catalogContainsExactFourVerifiedV4Files() {
        assertEquals(4, GigaAmModelCatalog.V4_RNNT_FILES.size());

        assertEquals("rnnt_encoder.onnx", GigaAmModelCatalog.RNNT_ENCODER.getName());
        assertEquals(
                "https://huggingface.co/guest363/gigaam-v4-e2e-rnnt-int8-onnx/resolve/main/rnnt_encoder.onnx",
                GigaAmModelCatalog.RNNT_ENCODER.getUrl()
        );
        assertEquals(240_507_216L, GigaAmModelCatalog.RNNT_ENCODER.getExpectedBytes());
        assertEquals(
                "6c975ed5909e6ccb97263f163ee7f67386e2b6ff26f27682e131391a904ac5fe",
                GigaAmModelCatalog.RNNT_ENCODER.getSha256()
        );

        assertEquals("rnnt_advance.onnx", GigaAmModelCatalog.RNNT_ADVANCE.getName());
        assertEquals(
                "https://huggingface.co/guest363/gigaam-v4-e2e-rnnt-int8-onnx/resolve/main/rnnt_advance.onnx",
                GigaAmModelCatalog.RNNT_ADVANCE.getUrl()
        );
        assertEquals(6_371_247L, GigaAmModelCatalog.RNNT_ADVANCE.getExpectedBytes());
        assertEquals(
                "f2662f86c17474ee5d382ee5e039fa88a119aff1ffdd49612494d64eae8950ec",
                GigaAmModelCatalog.RNNT_ADVANCE.getSha256()
        );

        assertEquals("gigaam_vocab.txt", GigaAmModelCatalog.VOCAB.getName());
        assertEquals(
                "https://huggingface.co/guest363/gigaam-v4-e2e-rnnt-int8-onnx/resolve/main/gigaam_vocab.txt",
                GigaAmModelCatalog.VOCAB.getUrl()
        );
        assertEquals(10_995L, GigaAmModelCatalog.VOCAB.getExpectedBytes());
        assertEquals(
                "755106f2cb7fda211a5414717b31b7984e2965d3d14e610eef3c104cafc892ac",
                GigaAmModelCatalog.VOCAB.getSha256()
        );

        assertEquals("silero_vad_16k_op15.onnx", GigaAmModelCatalog.SILERO_VAD.getName());
        assertEquals(
                "https://huggingface.co/istupakov/silero-vad-onnx/resolve/main/silero_vad_16k_op15.onnx",
                GigaAmModelCatalog.SILERO_VAD.getUrl()
        );
        assertEquals(1_250_932L, GigaAmModelCatalog.SILERO_VAD.getExpectedBytes());
        assertEquals(
                "59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b",
                GigaAmModelCatalog.SILERO_VAD.getSha256()
        );

        assertEquals(
                240_507_216L + 6_371_247L + 10_995L + 1_250_932L,
                GigaAmModelCatalog.TOTAL_EXPECTED_BYTES
        );
        assertSame(GigaAmModelCatalog.VOCAB, GigaAmModelCatalog.findByName("gigaam_vocab.txt"));
        assertNull(GigaAmModelCatalog.findByName("unknown.onnx"));
        assertNull(GigaAmModelCatalog.findByName(null));
    }

    @Test
    public void modelFileSpecValidatesFieldsAndCombinesCandidateUrls() {
        String validHash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        List<String> fallbacks = new ArrayList<String>();
        fallbacks.add("https://mirror.example/model.onnx");
        GigaAmModelCatalog.ModelFileSpec spec = new GigaAmModelCatalog.ModelFileSpec(
                "model.onnx",
                "https://primary.example/model.onnx",
                fallbacks,
                42L,
                validHash
        );
        fallbacks.add("https://mutated.example/model.onnx");
        assertEquals(
                Arrays.asList("https://primary.example/model.onnx", "https://mirror.example/model.onnx"),
                spec.allCandidateUrls()
        );

        assertThrowsIllegalArgument(() -> new GigaAmModelCatalog.ModelFileSpec(
                "../evil.onnx", "https://a", Collections.emptyList(), 1L, validHash
        ));
        assertThrowsIllegalArgument(() -> new GigaAmModelCatalog.ModelFileSpec(
                "a/b.onnx", "https://a", Collections.emptyList(), 1L, validHash
        ));
        assertThrowsIllegalArgument(() -> new GigaAmModelCatalog.ModelFileSpec(
                "ok.onnx", " ", Collections.emptyList(), 1L, validHash
        ));
        assertThrowsIllegalArgument(() -> new GigaAmModelCatalog.ModelFileSpec(
                "ok.onnx", "https://a", Collections.singletonList(" "), 1L, validHash
        ));
        assertThrowsIllegalArgument(() -> new GigaAmModelCatalog.ModelFileSpec(
                "ok.onnx", "https://a", Collections.emptyList(), 0L, validHash
        ));
        assertThrowsIllegalArgument(() -> new GigaAmModelCatalog.ModelFileSpec(
                "ok.onnx", "https://a", Collections.emptyList(), 1L, "not-a-sha256"
        ));
    }

    // ---- RealFft320 ----

    @Test
    public void realFft320MatchesNaiveDftOnMultiToneDoubleAndFloatSignals() {
        double[] doubleFrame = new double[RealFft320.SIZE];
        double[] floatAsDoubleFrame = new double[RealFft320.SIZE];
        for (int n = 0; n < RealFft320.SIZE; n++) {
            double sample = 0.5 * Math.sin(2.0 * Math.PI * 440.0 * n / SAMPLE_RATE)
                    + 0.3 * Math.cos(2.0 * Math.PI * 1000.0 * n / SAMPLE_RATE)
                    + 0.2 * Math.sin(2.0 * Math.PI * 3250.0 * n / SAMPLE_RATE);
            doubleFrame[n] = sample;
            floatAsDoubleFrame[n] = (float) sample;
        }

        double[] expectedDouble = naiveDftPowerSpectrum(doubleFrame);
        double[] actualDouble = RealFft320.computePowerSpectrum(doubleFrame);
        assertEquals(RealFft320.SPECTRUM_BINS, actualDouble.length);
        assertMaxAbsErrorBelow(actualDouble, expectedDouble, FFT_DOUBLE_TOLERANCE, "multi-tone double");

        double[] expectedFromFloat = naiveDftPowerSpectrum(floatAsDoubleFrame);
        double[] actualFromFloat = RealFft320.computePowerSpectrum(floatAsDoubleFrame);
        assertMaxAbsErrorBelow(
                actualFromFloat, expectedFromFloat, FFT_DOUBLE_TOLERANCE, "multi-tone float input vs DFT"
        );
        assertMaxRelErrorBelow(
                actualFromFloat, expectedDouble, FFT_FLOAT_TOLERANCE, "multi-tone float vs double DFT"
        );
    }

    @Test
    public void realFft320MatchesNaiveDftOnImpulseDcNyquistAndRandom() {
        double[] impulse = new double[RealFft320.SIZE];
        impulse[0] = 1.0;
        assertMaxAbsErrorBelow(
                RealFft320.computePowerSpectrum(impulse),
                naiveDftPowerSpectrum(impulse),
                FFT_DOUBLE_TOLERANCE,
                "impulse"
        );

        double[] dc = new double[RealFft320.SIZE];
        Arrays.fill(dc, 1.0);
        double[] dcActual = RealFft320.computePowerSpectrum(dc);
        assertEquals(102_400.0, dcActual[0], FFT_DOUBLE_TOLERANCE);
        assertMaxAbsErrorBelow(dcActual, naiveDftPowerSpectrum(dc), FFT_DOUBLE_TOLERANCE, "dc");

        double[] nyquist = new double[RealFft320.SIZE];
        for (int n = 0; n < nyquist.length; n++) {
            nyquist[n] = (n % 2 == 0) ? 1.0 : -1.0;
        }
        double[] nyquistActual = RealFft320.computePowerSpectrum(nyquist);
        assertEquals(102_400.0, nyquistActual[RealFft320.SPECTRUM_BINS - 1], FFT_DOUBLE_TOLERANCE);
        assertMaxAbsErrorBelow(
                nyquistActual, naiveDftPowerSpectrum(nyquist), FFT_DOUBLE_TOLERANCE, "nyquist"
        );

        Random random = new Random(42L);
        double[] noise = new double[RealFft320.SIZE];
        for (int n = 0; n < noise.length; n++) {
            noise[n] = random.nextDouble() * 2.0 - 1.0;
        }
        double[] expected = RealFft320.computePowerSpectrum(noise);
        double[] output = new double[RealFft320.SPECTRUM_BINS];
        double[] workReal = new double[RealFft320.SIZE];
        double[] workImag = new double[RealFft320.SIZE];
        RealFft320.computePowerSpectrumInto(noise, output, workReal, workImag);
        assertArrayEquals(expected, output, 0.0);
        assertMaxAbsErrorBelow(output, naiveDftPowerSpectrum(noise), FFT_DOUBLE_TOLERANCE, "random");

        assertThrowsIllegalArgument(() -> RealFft320.computePowerSpectrum(new double[RealFft320.SIZE - 1]));
        assertThrowsIllegalArgument(() -> RealFft320.computePowerSpectrum(noise, new double[160]));
    }

    // ---- MelFilterBank & LogMelExtractor ----

    @Test
    public void logMelExtractorMatchesFrameCountLayoutAndSilenceFloor() {
        LogMelExtractor extractor = new LogMelExtractor();

        assertEquals(0, extractor.frameCount(0));
        assertEquals(0, extractor.frameCount(319));
        assertTrue(extractor.extract(new float[319]).isEmpty());

        int sampleCount = 1600;
        int expectedFrames = (sampleCount - 320) / 160 + 1;
        assertEquals(expectedFrames, extractor.frameCount(sampleCount));

        LogMelExtractor.LogMelFeatures silence = extractor.extract(new float[sampleCount]);
        assertEquals(64, silence.getNMels());
        assertEquals(expectedFrames, silence.getNumFrames());
        assertEquals(64 * expectedFrames, silence.getData().length);
        for (int mel = 0; mel < silence.getNMels(); mel++) {
            for (int frame = 0; frame < silence.getNumFrames(); frame++) {
                float value = silence.at(mel, frame);
                assertTrue(Float.isFinite(value));
                assertEquals(SILENCE_LOG_FLOOR, value, 1e-6f);
                assertEquals(value, silence.getData()[mel * expectedFrames + frame], 0f);
            }
        }

        float[] tone = new float[sampleCount];
        for (int n = 0; n < tone.length; n++) {
            tone[n] = (float) (0.4 * Math.sin(2.0 * Math.PI * 1000.0 * n / SAMPLE_RATE)
                    + 0.2 * Math.sin(2.0 * Math.PI * 2500.0 * n / SAMPLE_RATE));
        }
        LogMelExtractor.LogMelFeatures toneFeatures = extractor.extract(tone);
        assertEquals(64, toneFeatures.getNMels());
        assertEquals(expectedFrames, toneFeatures.getNumFrames());
        float maxValue = Float.NEGATIVE_INFINITY;
        for (float value : toneFeatures.getData()) {
            assertTrue(Float.isFinite(value));
            if (value > maxValue) {
                maxValue = value;
            }
        }
        assertTrue("Expected tone energy well above silence floor", maxValue > SILENCE_LOG_FLOOR + 5f);

        assertEquals(1000.0, MelFilterBank.melToHz(MelFilterBank.hzToMel(1000.0)), 1e-9);
        double[] hann = MelFilterBank.hannWindow(320);
        assertEquals(0.0, hann[0], 1e-12);
        assertEquals(1.0, hann[160], 1e-12);
        assertEquals(hann[1], hann[319], 1e-12);
    }

    // ---- GigaAmVocabulary ----

    @Test
    public void vocabularyPreservesLastIndex1023AndRendersSentencePiece() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("<unk> 0\r\n");
        sb.append("\u2581Привет 1\r\n");
        sb.append(", 2\r\n");
        sb.append("\u2581мир 3\r\n");
        for (int i = 4; i < 1023; i++) {
            sb.append('t').append(i).append(' ').append(i).append("\r\n");
        }
        sb.append("Ь 1023\r\n");

        File vocabFile = tempFolder.newFile("gigaam_vocab.txt");
        Files.write(vocabFile.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));

        GigaAmVocabulary vocab = GigaAmVocabulary.fromFile(vocabFile);
        assertEquals(1024, vocab.size());
        assertEquals(1023, vocab.getLastIndex());
        assertEquals(1024, vocab.getBlankId());
        assertEquals("Ь", vocab.tokenAt(1023));

        int[] tokens = new int[] { -1, 1, 2, 3, 1024, 1023, 9999, -5 };
        assertEquals("Привет, мирЬ", vocab.renderRnnt(tokens));
        assertEquals("Привет, мирЬ", vocab.renderRnnt(Arrays.asList(-1, 1, 2, 3, 1024, 1023, 9999)));
        assertEquals("", vocab.renderRnnt(new int[0]));
        assertFalse(vocab.toString().contains("Привет"));
    }

    @Test
    public void vocabularyRejectsMalformedAndNonSequentialEntries() {
        assertThrowsIllegalArgument(() -> GigaAmVocabulary.parse(""));
        assertThrowsIllegalArgument(() -> GigaAmVocabulary.parse("tokenWithoutIndex\n"));
        assertThrowsIllegalArgument(() -> GigaAmVocabulary.parse(" 0\n"));
        assertThrowsIllegalArgument(() -> GigaAmVocabulary.parse("a 0\nb 2\n"));
        assertThrowsIllegalArgument(() -> GigaAmVocabulary.parse("a 1\nb 2\n"));
        assertThrowsIllegalArgument(() -> GigaAmVocabulary.parse("a abc\n"));
    }

    // ---- RnntTokenExtractor ----

    @Test
    public void rnntTokenExtractorHandlesFlatNestedAndNanSafeArgmax() {
        long[] flatLongs = new long[] {
                10L, 99L, 88L, 77L,
                -1L, 55L, 44L, 33L,
                1023L, 22L, 11L, 0L
        };
        assertArrayEquals(new int[] { 10, 1023 }, RnntTokenExtractor.extractFromLongs(flatLongs, 3, 2, 2));
        assertArrayEquals(new int[] { 10, 1023 }, RnntTokenExtractor.extractFromLongs(new long[] { -1L, 10L, 1024L, 1023L }, 1024));
        assertArrayEquals(new int[] { 1, 5 }, RnntTokenExtractor.extractFromInts(new int[] { -1, 1, 1024, 5 }, 1024));

        long[][][] nestedLongs = new long[][][] {
                new long[][] { new long[] { 7L, 99L }, new long[] { 50L } },
                new long[][] { new long[] { 1024L } },
                new long[][] { new long[] { -1L } },
                new long[][] { new long[] { 1023L } }
        };
        assertArrayEquals(new int[] { 7, 1023 }, RnntTokenExtractor.extractFromNestedOutput(nestedLongs, 1024));

        int[][][] nestedInts = new int[][][] {
                new int[][] { new int[] { 2 } },
                new int[][] { new int[] { -1 } },
                new int[][] { new int[] { 4 } }
        };
        assertArrayEquals(new int[] { 2, 4 }, RnntTokenExtractor.extractFromNestedOutput(nestedInts, 1024));

        assertThrowsIllegalArgument(() -> RnntTokenExtractor.extractFromLongs(
                new long[] { (long) Integer.MAX_VALUE + 1L }, 1, 1, 1
        ));
        assertThrowsIllegalArgument(() -> RnntTokenExtractor.extractFromInts(new int[] { 1, 2 }, 2, 2, 1));
        assertThrowsIllegalArgument(() -> RnntTokenExtractor.extractFromNestedOutput("invalid", 1024));

        assertEquals(2, RnntTokenExtractor.argmax(new float[] { Float.NaN, -1.0f, 0.5f, Float.NaN }));
        assertEquals(RnntTokenExtractor.NO_TOKEN, RnntTokenExtractor.argmax(new float[] { Float.NaN, Float.NaN }));
        assertEquals(0, RnntTokenExtractor.argmax(new float[] { Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY }));
        assertEquals(1, RnntTokenExtractor.argmax(new float[] { 99f, Float.NaN, 3.0f, 1.0f }, 1, 3));
        assertEquals(1024, RnntTokenExtractor.greedyStep(new float[] { Float.NaN }, 1024));

        assertTrue(RnntTokenExtractor.shouldAdvanceTime(1024, 0));
        assertFalse(RnntTokenExtractor.shouldAdvanceTime(42, 2));
        assertTrue(RnntTokenExtractor.shouldAdvanceTime(42, 3));
    }

    // ---- StreamingConfig & StreamingVadWindow ----

    @Test
    public void streamingConfigDefaultsAndValidationMatchSpec() {
        StreamingConfig defaults = new StreamingConfig();
        assertEquals(16_000, defaults.getSampleRate());
        assertEquals(512, defaults.getVadFrameSize());
        assertEquals(0.5f, defaults.getVadStartThreshold(), 0f);
        assertEquals(0.35f, defaults.getVadEndThreshold(), 0f);
        assertEquals(300, defaults.getPreRollMs());
        assertEquals(700, defaults.getSilenceFinalMs());
        assertEquals(12_000, defaults.getMaxWindowMs());
        assertEquals(400, defaults.getOverlapMs());
        assertEquals(600, defaults.getDraftIntervalMs());
        assertEquals(3, defaults.getMinSpeechFrames());
        assertEquals(300_000L, defaults.getMaxSessionDurationMs());
        assertEquals(128, defaults.getMaxQueuedChunks());
        assertEquals(4_800, defaults.getPreRollSamples());
        assertEquals(11_200, defaults.getSilenceFinalSamples());
        assertEquals(192_000, defaults.getMaxWindowSamples());
        assertEquals(6_400, defaults.getOverlapSamples());
        assertEquals(9_600, defaults.getDraftIntervalSamples());

        assertThrowsIllegalArgument(() -> StreamingConfig.builder()
                .vadStartThreshold(0.3f).vadEndThreshold(0.4f).build());
        assertThrowsIllegalArgument(() -> StreamingConfig.builder()
                .vadStartThreshold(Float.NaN).build());
        assertThrowsIllegalArgument(() -> StreamingConfig.builder()
                .maxWindowMs(1000).overlapMs(1000).build());
    }

    @Test
    public void streamingVadWindowHandlesSilencePreRollHysteresisAndSpikes() {
        StreamingVadWindow window = new StreamingVadWindow();
        for (int i = 0; i < 15; i++) {
            assertSame(
                    StreamingVadWindow.WindowAction.None.INSTANCE,
                    window.processFrame(constantFrame(i + 1.0f), 0.1f)
            );
        }
        assertNull(window.finish());

        // Silence with 0.4f (inside hysteresis band [0.35, 0.5)) must NOT start speech.
        assertSame(
                StreamingVadWindow.WindowAction.None.INSTANCE,
                window.processFrame(constantFrame(100.0f), 0.4f)
        );

        // Pre-roll frames before speech onset.
        for (int i = 0; i < 10; i++) {
            window.processFrame(constantFrame(10.0f + i), 0.05f);
        }
        // Speech starts at 0.8f, stays active at 0.4f (hysteresis), and stays active at 0.35f.
        window.processFrame(constantFrame(50.0f), 0.8f);
        window.processFrame(constantFrame(51.0f), 0.4f);
        window.processFrame(constantFrame(52.0f), 0.35f);
        float[] tail = window.finish();
        assertNotNull(tail);
        // 4800 pre-roll + 3 speech frames (1536) = 6336 samples.
        assertEquals(4800 + 3 * 512, tail.length);
        assertEquals(19.0f, tail[4800 - 1], 0f);
        assertEquals(50.0f, tail[4800], 0f);

        // Short spike (< minSpeechFrames = 3) must be filtered out on silence commit and finish.
        window.processFrame(constantFrame(1.0f), 0.9f);
        window.processFrame(constantFrame(2.0f), 0.9f);
        for (int i = 0; i < 25; i++) {
            assertSame(
                    StreamingVadWindow.WindowAction.None.INSTANCE,
                    window.processFrame(constantFrame(0.0f), 0.0f)
            );
        }
        assertNull(window.finish());
    }

    @Test
    public void streamingVadWindowCommitsOn700MsSilenceAndTreatsNanAsZero() {
        StreamingVadWindow window = new StreamingVadWindow();
        for (int i = 0; i < 4; i++) {
            window.processFrame(constantFrame(0.25f), 0.9f);
        }
        StreamingVadWindow.WindowAction committed = null;
        for (int i = 0; i < 22; i++) {
            // Alternate NaN and 0.1f; both must be treated as silence.
            float prob = (i % 2 == 0) ? Float.NaN : 0.1f;
            StreamingVadWindow.WindowAction action = window.processFrame(constantFrame(0.0f), prob);
            if (action instanceof StreamingVadWindow.WindowAction.CommitPhrase) {
                committed = action;
                assertEquals(22, i + 1);
                break;
            }
        }
        assertNotNull(committed);
        StreamingVadWindow.WindowAction.CommitPhrase phrase =
                (StreamingVadWindow.WindowAction.CommitPhrase) committed;
        assertFalse(phrase.isKeepOverlap());
        assertEquals(4 * 512 + 22 * 512, phrase.getSamples().length);
    }

    @Test
    public void streamingVadWindowSplitsAt12sWithExact400msOverlapAndPreservesSilenceTail() {
        StreamingVadWindow window = new StreamingVadWindow();
        StreamingVadWindow.WindowAction.CommitPhrase split = null;
        for (int frameIndex = 1; frameIndex <= 375; frameIndex++) {
            float[] frame = constantFrame(frameIndex);
            StreamingVadWindow.WindowAction action = window.processFrame(frame, 0.9f, 7_000L);
            if (action instanceof StreamingVadWindow.WindowAction.CommitPhrase) {
                split = (StreamingVadWindow.WindowAction.CommitPhrase) action;
                assertEquals(375, frameIndex);
                break;
            }
            assertSame(
                    "Lag 7000ms must skip EvaluateDraft",
                    StreamingVadWindow.WindowAction.None.INSTANCE,
                    action
            );
        }
        assertNotNull(split);
        assertTrue(split.isKeepOverlap());
        assertEquals(192_000, split.getSamples().length);

        float[] expectedOverlap = Arrays.copyOfRange(
                split.getSamples(),
                split.getSamples().length - 6_400,
                split.getSamples().length
        );
        // Continue speech with 3 frames so finish() returns overlap + new frames.
        for (int i = 0; i < 3; i++) {
            window.processFrame(constantFrame(900.0f + i), 0.9f, 7_000L);
        }
        float[] nextWindow = window.finish();
        assertNotNull(nextWindow);
        assertEquals(6_400 + 3 * 512, nextWindow.length);
        assertArrayEquals(expectedOverlap, Arrays.copyOf(nextWindow, 6_400), 0f);
        assertEquals(900.0f, nextWindow[6_400], 0f);

        // Verify silence tail is preserved across max-window split (20 silent frames before split,
        // so only 2 more silent frames close the window without emitting a bogus phrase).
        for (int i = 0; i < 355; i++) {
            window.processFrame(constantFrame(1.0f), 0.9f, 7_000L);
        }
        StreamingVadWindow.WindowAction silenceSplit = StreamingVadWindow.WindowAction.None.INSTANCE;
        for (int i = 0; i < 20; i++) {
            silenceSplit = window.processFrame(constantFrame(0.0f), 0.0f, 7_000L);
        }
        assertTrue(silenceSplit instanceof StreamingVadWindow.WindowAction.CommitPhrase);
        assertTrue(((StreamingVadWindow.WindowAction.CommitPhrase) silenceSplit).isKeepOverlap());
        assertSame(
                StreamingVadWindow.WindowAction.None.INSTANCE,
                window.processFrame(constantFrame(0.0f), 0.0f, 7_000L)
        );
        assertSame(
                StreamingVadWindow.WindowAction.None.INSTANCE,
                window.processFrame(constantFrame(0.0f), 0.0f, 7_000L)
        );
        assertNull(window.finish());
    }

    @Test
    public void streamingVadWindowAppliesAdaptiveLagTiersAndRedactsAndZeroesClear() {
        assertEquals(19, firstDraftFrameAtLag(0L));
        assertEquals(19, firstDraftFrameAtLag(1_000L));
        assertEquals(38, firstDraftFrameAtLag(1_001L));
        assertEquals(38, firstDraftFrameAtLag(3_000L));
        assertEquals(75, firstDraftFrameAtLag(3_001L));
        assertEquals(75, firstDraftFrameAtLag(6_000L));
        assertEquals(-1, firstDraftFrameAtLag(7_000L));

        float[] secret = constantFrame(0.12345f);
        StreamingVadWindow.WindowAction.EvaluateDraft draft =
                new StreamingVadWindow.WindowAction.EvaluateDraft(secret);
        StreamingVadWindow.WindowAction.CommitPhrase commit =
                new StreamingVadWindow.WindowAction.CommitPhrase(secret, true);
        assertFalse(draft.toString().contains("0.12345"));
        assertTrue(draft.toString().contains("512"));
        assertFalse(commit.toString().contains("0.12345"));
        assertTrue(commit.toString().contains("keepOverlap=true"));

        StreamingVadWindow window = new StreamingVadWindow();
        window.processFrame(secret, 0.9f);
        assertFalse(window.toString().contains("0.12345"));
        assertFalse(window.areInternalBuffersZeroed());
        window.clear();
        assertTrue(window.areInternalBuffersZeroed());
        assertNull(window.finish());
    }

    // ---- ModelFileVerifier ----

    @Test
    public void modelFileVerifierChecksSha256AtomicPromoteSymlinkAndCleanup() throws IOException {
        byte[] payload = new byte[70_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        File dir = tempFolder.newFolder("models");
        File validSource = new File(dir, "sample.bin.part");
        Files.write(validSource.toPath(), payload);
        String expectedSha = ModelFileVerifier.computeSha256(validSource);
        assertEquals(64, expectedSha.length());

        GigaAmModelCatalog.ModelFileSpec spec = new GigaAmModelCatalog.ModelFileSpec(
                "sample.bin",
                "https://example.invalid/sample.bin",
                Collections.emptyList(),
                payload.length,
                expectedSha
        );

        assertFalse(ModelFileVerifier.areAllFilesReady(dir, Collections.singletonList(spec)));
        assertFalse(ModelFileVerifier.areAllFilesReady(dir));
        assertTrue(ModelFileVerifier.verifyFile(validSource, spec));

        // Atomic promote succeeds for valid .part.
        File target = new File(dir, "sample.bin");
        assertTrue(ModelFileVerifier.promotePartFile(validSource, target, spec));
        assertFalse(validSource.exists());
        assertTrue(target.isFile());
        assertTrue(ModelFileVerifier.areAllFilesReady(dir, Collections.singletonList(spec)));

        // Checksum mismatch deletes .part and returns false.
        byte[] corrupted = Arrays.copyOf(payload, payload.length);
        corrupted[0] ^= 0x01;
        File badChecksumPart = new File(dir, "bad_checksum.part");
        Files.write(badChecksumPart.toPath(), corrupted);
        assertFalse(ModelFileVerifier.verifyFile(badChecksumPart, spec));
        assertFalse(ModelFileVerifier.promotePartFile(badChecksumPart, new File(dir, "out1.bin"), spec));
        assertFalse(badChecksumPart.exists());

        // Size mismatch deletes .part and returns false.
        File badSizePart = new File(dir, "bad_size.part");
        Files.write(badSizePart.toPath(), new byte[] { 1, 2, 3 });
        assertFalse(ModelFileVerifier.promotePartFile(badSizePart, new File(dir, "out2.bin"), spec));
        assertFalse(badSizePart.exists());

        // Symlink .part is rejected without touching symlink target.
        Path symlinkPart = dir.toPath().resolve("symlink.part");
        Files.createSymbolicLink(symlinkPart, target.toPath());
        assertFalse(ModelFileVerifier.verifyFile(symlinkPart.toFile(), spec));
        assertFalse(ModelFileVerifier.promotePartFile(symlinkPart.toFile(), new File(dir, "out3.bin"), spec));
        assertTrue(target.isFile());
        assertTrue(Files.isSymbolicLink(symlinkPart));

        // deleteModelFiles deletes both final and .part files while preserving unrelated files.
        File leftoverPart = new File(dir, "sample.bin.part");
        Files.write(leftoverPart.toPath(), new byte[] { 9 });
        File unrelated = new File(dir, "keep.txt");
        Files.write(unrelated.toPath(), new byte[] { 1 });
        ModelFileVerifier.deleteModelFiles(dir, Collections.singletonList(spec));
        assertFalse(target.exists());
        assertFalse(leftoverPart.exists());
        assertTrue(unrelated.exists());
    }

    // ---- Helpers ----

    private static int firstDraftFrameAtLag(long lagMs) {
        StreamingVadWindow window = new StreamingVadWindow();
        float[] frame = constantFrame(0.2f);
        for (int i = 1; i <= 100; i++) {
            StreamingVadWindow.WindowAction action = window.processFrame(frame, 0.9f, lagMs);
            if (action instanceof StreamingVadWindow.WindowAction.EvaluateDraft) {
                return i;
            }
        }
        return -1;
    }

    private static float[] constantFrame(float value) {
        float[] frame = new float[StreamingConfig.VAD_FRAME_SIZE];
        Arrays.fill(frame, value);
        return frame;
    }

    private static double[] naiveDftPowerSpectrum(double[] frame) {
        int size = frame.length;
        int bins = size / 2 + 1;
        double[] power = new double[bins];
        for (int k = 0; k < bins; k++) {
            double real = 0.0;
            double imag = 0.0;
            for (int n = 0; n < size; n++) {
                double angle = -2.0 * Math.PI * ((k * n) % size) / size;
                real += frame[n] * Math.cos(angle);
                imag += frame[n] * Math.sin(angle);
            }
            power[k] = real * real + imag * imag;
        }
        return power;
    }

    private static void assertMaxAbsErrorBelow(
            double[] actual,
            double[] expected,
            double tolerance,
            String label
    ) {
        double maxError = 0.0;
        for (int bin = 0; bin < actual.length; bin++) {
            double error = Math.abs(actual[bin] - expected[bin]);
            if (error > maxError) {
                maxError = error;
            }
        }
        assertTrue(
                label + " maxAbsError=" + maxError + " exceeded tolerance=" + tolerance,
                maxError < tolerance
        );
    }

    private static void assertMaxRelErrorBelow(
            double[] actual,
            double[] expected,
            double tolerance,
            String label
    ) {
        double maxRelError = 0.0;
        for (int bin = 0; bin < actual.length; bin++) {
            double denom = Math.max(1.0, expected[bin]);
            double relError = Math.abs(actual[bin] - expected[bin]) / denom;
            if (relError > maxRelError) {
                maxRelError = relError;
            }
        }
        assertTrue(
                label + " maxRelError=" + maxRelError + " exceeded tolerance=" + tolerance,
                maxRelError < tolerance
        );
    }

    private static void assertThrowsIllegalArgument(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        fail("Expected IllegalArgumentException");
    }
}
