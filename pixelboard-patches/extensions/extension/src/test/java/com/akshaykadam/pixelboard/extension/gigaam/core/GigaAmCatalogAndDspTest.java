package com.akshaykadam.pixelboard.extension.gigaam.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.EngineKind;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelFileSpec;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelProfile;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.PreprocessorKind;
import com.akshaykadam.pixelboard.extension.gigaam.core.LogMelExtractor.LogMelFeatures;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * Pure JVM JUnit 4 tests for the 35-model GigaAM catalog, CTC/blank vocabulary handling,
 * 400-point real FFT accuracy, and centered 400-point Log-Mel extractor.
 */
public final class GigaAmCatalogAndDspTest {
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final double FFT_TOLERANCE = 1e-6;

    @Test
    public void catalogContainsAll35ValidProfilesWithUniqueIdsAndExactSums() {
        List<ModelProfile> profiles = GigaAmModelCatalog.allProfiles();
        assertEquals(35, profiles.size());

        ModelProfile def = GigaAmModelCatalog.defaultProfile();
        assertSame(def, profiles.get(0));
        assertEquals(GigaAmModelCatalog.DEFAULT_MODEL_ID, def.getId());
        assertEquals("", def.getSubdirName());
        assertTrue(def.isDefault());
        assertEquals(EngineKind.V4_FUSED_RNNT, def.getEngineKind());
        assertEquals(PreprocessorKind.V4_UNCENTERED_320, def.getPreprocessorKind());
        assertEquals(GigaAmModelCatalog.TOTAL_EXPECTED_BYTES, def.getTotalExpectedBytes());

        assertSame(def, GigaAmModelCatalog.findProfileByDirName(""));
        assertSame(def, GigaAmModelCatalog.findProfileByDirName("gigaam_v4_models"));
        assertSame(def, GigaAmModelCatalog.findProfileByDirName("gigaam_models"));
        assertNull(GigaAmModelCatalog.findProfileByDirName("non_existent_model"));
        assertSame(def, GigaAmModelCatalog.resolveProfileOrDefault("non_existent_model"));
        assertSame(def, GigaAmModelCatalog.resolveProfileOrDefault(null));

        Set<String> seenIds = new HashSet<String>();
        Set<String> seenSubdirs = new HashSet<String>();
        for (ModelProfile profile : profiles) {
            assertTrue("Duplicate profile id: " + profile.getId(), seenIds.add(profile.getId()));
            assertTrue("Duplicate subdir: " + profile.getSubdirName(),
                    seenSubdirs.add(profile.getSubdirName()));
            assertSame(profile, GigaAmModelCatalog.findProfile(profile.getId()));
            assertSame(profile, GigaAmModelCatalog.resolveProfileOrDefault(profile.getId()));
            assertSame(profile, GigaAmModelCatalog.findProfileByDirName(profile.getSubdirName()));
            if (!profile.isDefault()) {
                assertFalse(profile.isDefault());
                assertEquals(profile.getId(), profile.getSubdirName());
            }

            List<ModelFileSpec> files = profile.getFiles();
            assertFalse(files.isEmpty());
            long sum = 0L;
            boolean hasVad = false;
            boolean hasEncoder = false;
            boolean hasVocab = false;
            for (ModelFileSpec spec : files) {
                assertTrue("Expected positive size for " + spec.getName(),
                        spec.getExpectedBytes() > 0L);
                assertTrue("Invalid SHA-256 for " + spec.getName(),
                        SHA256_HEX.matcher(spec.getSha256()).matches());
                sum += spec.getExpectedBytes();
                if (GigaAmModelCatalog.SILERO_VAD.getName().equals(spec.getName())) {
                    hasVad = true;
                }
                if (profile.getEncoderFileName().equals(spec.getName())) {
                    hasEncoder = true;
                }
                if (profile.getVocabFileName().equals(spec.getName())) {
                    hasVocab = true;
                }
            }
            assertEquals("Total bytes mismatch for " + profile.getId(),
                    sum, profile.getTotalExpectedBytes());
            assertTrue("Missing VAD in " + profile.getId(), hasVad);
            assertTrue("Missing encoder in " + profile.getId(), hasEncoder);
            assertTrue("Missing vocab in " + profile.getId(), hasVocab);
        }
    }

    @Test
    public void catalogIncludesExternalDataFilesAndModelMetadata() {
        ModelProfile multiFp32 = GigaAmModelCatalog.findProfile("multi_v2_e2e_rnnt_fp32");
        assertNotNull(multiFp32);
        assertTrue(multiFp32.isRequiresLanguageVector());
        assertEquals(3, multiFp32.getMaxTokensPerStep());
        assertNotNull(multiFp32.findFileByName("multilingual_v2_rnnt_encoder.onnx.data"));
        assertTrue(multiFp32.getTotalExpectedBytes() > Integer.MAX_VALUE);

        ModelProfile multiLargeFp32 = GigaAmModelCatalog.findProfile("multi_v1_large_ctc_fp32");
        assertNotNull(multiLargeFp32);
        assertEquals(EngineKind.CTC_SINGLE, multiLargeFp32.getEngineKind());
        assertEquals("log_probs", multiLargeFp32.getCtcOutputName());
        assertNotNull(multiLargeFp32.findFileByName("multilingual_large_ctc.onnx.data"));
        assertTrue(multiLargeFp32.getTotalExpectedBytes() > Integer.MAX_VALUE);

        ModelProfile v4E2eCtc = GigaAmModelCatalog.findProfile("v4_e2e_ctc_int8");
        assertNotNull(v4E2eCtc);
        assertEquals(EngineKind.CTC_DUAL_HEAD, v4E2eCtc.getEngineKind());
        assertEquals("e2e_log_probs", v4E2eCtc.getCtcOutputName());

        ModelProfile v4RawCtc = GigaAmModelCatalog.findProfile("v4_ctc_int8");
        assertNotNull(v4RawCtc);
        assertEquals(EngineKind.CTC_DUAL_HEAD, v4RawCtc.getEngineKind());
        assertEquals("raw_log_probs", v4RawCtc.getCtcOutputName());

        ModelProfile v2Rnnt = GigaAmModelCatalog.findProfile("v2_rnnt_int8");
        assertNotNull(v2Rnnt);
        assertEquals(PreprocessorKind.V2_CENTERED_400, v2Rnnt.getPreprocessorKind());
        assertEquals(3, v2Rnnt.getMaxTokensPerStep());
    }

    @Test
    public void vocabularyDetectsBlkStripsUnkAndCollapsesCtc() {
        String content = "<unk> 0\n"
                + "a 1\n"
                + "\u2581b 2\n"
                + "<blk> 3\n";
        GigaAmVocabulary vocab = GigaAmVocabulary.parse(content);
        assertEquals(4, vocab.size());
        assertEquals(3, vocab.getBlankId());

        // Consecutive duplicates collapse, blank separates identical tokens, <unk> and <blk> stripped.
        assertEquals("aa", vocab.renderCtc(new int[]{1, 1, 3, 1}));
        assertEquals("a b", vocab.renderCtc(new int[]{0, 1, 1, 3, 3, 2, 2, 0, 99, -1}));
        // When <unk> sits between identical tokens, prevTokenId updates to 0 so both 'a' tokens survive.
        assertEquals("aa", vocab.renderCtc(new int[]{1, 0, 1}));
        assertEquals("a b", vocab.renderRnnt(new int[]{0, 1, 3, 2, -1, 99}));

        // Backwards-compatible default blankId == size when <blk> is absent.
        GigaAmVocabulary noBlk = GigaAmVocabulary.parse("\u2581hi 0\n! 1\n");
        assertEquals(2, noBlk.getBlankId());
        assertEquals("hi!", noBlk.renderRnnt(new int[]{0, 2, 1}));
    }

    @Test
    public void realFft400MatchesReferenceDft() {
        Random random = new Random(42L);
        double[] frame = new double[RealFft400.SIZE];
        for (int i = 0; i < frame.length; i++) {
            frame[i] = random.nextDouble() * 2.0 - 1.0;
        }
        double[] actual = RealFft400.computePowerSpectrum(frame);
        double[] expected = referencePowerSpectrum(frame);

        assertEquals(expected.length, actual.length);
        double maxDiff = 0.0;
        for (int k = 0; k < expected.length; k++) {
            double diff = Math.abs(actual[k] - expected[k]);
            if (diff > maxDiff) {
                maxDiff = diff;
            }
        }
        assertTrue("RealFft400 max abs diff too large: " + maxDiff, maxDiff < FFT_TOLERANCE);
    }

    @Test
    public void logMelExtractorV2HandlesNormalAndShortInputs() {
        LogMelExtractor v2 = new LogMelExtractor(PreprocessorKind.V2_CENTERED_400);
        assertEquals(PreprocessorKind.V2_CENTERED_400, v2.getKind());
        assertEquals(1, v2.minSamples());
        assertEquals(0, v2.frameCount(0));
        assertTrue(v2.extract(new float[0]).isEmpty());

        int[] lengths = {1, 50, 400, 16_000};
        Random random = new Random(123L);
        for (int length : lengths) {
            float[] pcm = new float[length];
            for (int i = 0; i < length; i++) {
                pcm[i] = (float) (Math.sin(2.0 * Math.PI * 440.0 * i / 16_000.0) * 0.25
                        + (random.nextDouble() - 0.5) * 0.01);
            }
            int expectedFrames = length / 160 + 1;
            assertEquals("frameCount mismatch for length=" + length,
                    expectedFrames, v2.frameCount(length));

            LogMelFeatures features = v2.extract(pcm);
            assertEquals(64, features.getNMels());
            assertEquals(expectedFrames, features.getNumFrames());
            float[] data = features.getData();
            for (int i = 0; i < data.length; i++) {
                assertTrue("Non-finite feature at index " + i + " for length=" + length,
                        Float.isFinite(data[i]));
            }
        }
    }

    private static double[] referencePowerSpectrum(double[] frame) {
        int n = frame.length;
        int bins = n / 2 + 1;
        double[] power = new double[bins];
        double negTwoPiOverN = -2.0 * Math.PI / n;
        for (int k = 0; k < bins; k++) {
            double re = 0.0;
            double im = 0.0;
            for (int t = 0; t < n; t++) {
                double angle = negTwoPiOverN * k * t;
                re += frame[t] * Math.cos(angle);
                im += frame[t] * Math.sin(angle);
            }
            power[k] = re * re + im * im;
        }
        return power;
    }
}
