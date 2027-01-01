package com.akshaykadam.pixelboard.extension.gigaam.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmVocabulary;

import java.io.File;
import java.io.IOException;
import java.nio.FloatBuffer;

import org.junit.Test;

/**
 * Pure JVM tests for GigaAM engine helpers (argmax, encoded length clamping,
 * CTC decoding, and profile directory dispatch mapping).
 */
public final class GigaAmEngineHelpersTest {
    @Test
    public void argmaxSelectsHighestValueAndRespectsOffsetAndNan() {
        float[] values = {
                99.0f, 100.0f,
                -3.0f, -1.0f, -2.5f,
                Float.NaN, -5.0f, Float.NaN,
                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY
        };
        FloatBuffer buffer = FloatBuffer.wrap(values);

        assertEquals(1, GigaAmCtcEngine.argmax(buffer, 2, 3));
        assertEquals(1, GigaAmCtcEngine.argmax(buffer, 5, 3));
        assertEquals(0, GigaAmCtcEngine.argmax(buffer, 8, 2));

        // Non-zero buffer position with relative offset.
        buffer.position(2);
        assertEquals(1, GigaAmCtcEngine.argmax(buffer, buffer.position(), 3));
    }

    @Test(expected = IllegalArgumentException.class)
    public void argmaxRejectsEmptySlice() {
        GigaAmCtcEngine.argmax(FloatBuffer.wrap(new float[]{1.0f}), 0, 0);
    }

    @Test
    public void ctcFallbackEncodedLengthMatchesSubsamplingByFour() {
        assertEquals(0, GigaAmCtcEngine.computeFallbackEncodedLength(-5));
        assertEquals(0, GigaAmCtcEngine.computeFallbackEncodedLength(0));
        assertEquals(1, GigaAmCtcEngine.computeFallbackEncodedLength(1));
        assertEquals(1, GigaAmCtcEngine.computeFallbackEncodedLength(4));
        assertEquals(2, GigaAmCtcEngine.computeFallbackEncodedLength(5));
        assertEquals(25, GigaAmCtcEngine.computeFallbackEncodedLength(100));
        assertEquals(26, GigaAmCtcEngine.computeFallbackEncodedLength(101));
    }

    @Test
    public void ctcArgmaxCollapsesDuplicatesAndSkipsBlanks() {
        GigaAmVocabulary vocab = GigaAmVocabulary.parse("а 0\nб 1\n\u2581 2\n<blk> 3\n");
        // [a, a, blk, a, space, b, b, blk] -> "аа б"
        float[] frameLogProbs = {
                5.0f, 0.0f, 0.0f, 0.0f,
                2.0f, 1.0f, 0.0f, 0.0f,
                0.0f, 0.0f, 0.0f, 4.0f,
                3.0f, 1.0f, 0.0f, 0.0f,
                0.0f, 0.0f, 6.0f, 0.0f,
                0.0f, 7.0f, 0.0f, 0.0f,
                0.0f, 2.0f, 0.0f, 0.0f,
                0.0f, 0.0f, 0.0f, 9.0f
        };
        FloatBuffer buffer = FloatBuffer.wrap(frameLogProbs);
        int vocabSize = 4;
        int validFrames = 8;
        int[] tokens = new int[validFrames];
        for (int t = 0; t < validFrames; t++) {
            tokens[t] = GigaAmCtcEngine.argmax(buffer, t * vocabSize, vocabSize);
        }
        assertEquals("аа б", vocab.renderCtc(tokens));
    }

    @Test
    public void clampEncodedLengthHandlesBoundsAndZero() {
        assertEquals(0, GigaAmV4RnntEngine.clampEncodedLength(-3L, 10));
        assertEquals(0, GigaAmV4RnntEngine.clampEncodedLength(0L, 10));
        assertEquals(0, GigaAmV4RnntEngine.clampEncodedLength(5L, 0));
        assertEquals(5, GigaAmV4RnntEngine.clampEncodedLength(5L, 10));
        assertEquals(10, GigaAmV4RnntEngine.clampEncodedLength(10L, 10));
        assertEquals(10, GigaAmV4RnntEngine.clampEncodedLength(99L, 10));
        assertEquals(10, GigaAmV4RnntEngine.clampEncodedLength(Long.MAX_VALUE, 10));
    }

    @Test
    public void extractEncodedLengthSupportsNestedAndScalarTypes() {
        assertEquals(42L, GigaAmV4RnntEngine.extractEncodedLength(new long[]{42L}));
        assertEquals(17L, GigaAmV4RnntEngine.extractEncodedLength(new int[]{17}));
        assertEquals(9L, GigaAmV4RnntEngine.extractEncodedLength(new Object[]{new long[]{9L}}));
        assertEquals(7L, GigaAmV4RnntEngine.extractEncodedLength(Integer.valueOf(7)));
        assertEquals(0L, GigaAmV4RnntEngine.extractEncodedLength(new long[0]));
        assertEquals(0L, GigaAmV4RnntEngine.extractEncodedLength(new Object[0]));
    }

    @Test
    public void resolveProfileMapsAllCatalogProfilesAndLegacyFallback() throws IOException {
        for (GigaAmModelCatalog.ModelProfile profile : GigaAmModelCatalog.allProfiles()) {
            String dirName = profile.getSubdirName().isEmpty()
                    ? "gigaam_v4_models"
                    : profile.getSubdirName();
            GigaAmModelCatalog.ModelProfile resolved =
                    GigaAmAsrEngineFactory.resolveProfile(new File("/tmp/models", dirName));
            assertNotNull("Expected profile for dir " + dirName, resolved);
            assertEquals(profile.getId(), resolved.getId());
            assertEquals(profile.getEngineKind(), resolved.getEngineKind());
        }

        // Legacy alternate default directory name.
        assertEquals(
                GigaAmModelCatalog.DEFAULT_MODEL_ID,
                GigaAmAsrEngineFactory.resolveProfile(new File("/tmp/models", "gigaam_models"))
                        .getId());

        // Custom directory containing rnnt_encoder.onnx + rnnt_advance.onnx falls back to default.
        File customDir = createTempDir("gigaam-custom-");
        try {
            File encoder = new File(customDir, GigaAmModelCatalog.RNNT_ENCODER.getName());
            File advance = new File(customDir, GigaAmModelCatalog.RNNT_ADVANCE.getName());
            if (!encoder.createNewFile() || !advance.createNewFile()) {
                fail("Failed to create temp marker files");
            }
            assertEquals(
                    GigaAmModelCatalog.DEFAULT_MODEL_ID,
                    GigaAmAsrEngineFactory.resolveProfile(customDir).getId());
        } finally {
            new File(customDir, GigaAmModelCatalog.RNNT_ENCODER.getName()).delete();
            new File(customDir, GigaAmModelCatalog.RNNT_ADVANCE.getName()).delete();
            customDir.delete();
        }

        // Unknown empty directory throws.
        File unknownDir = new File("/tmp/nonexistent-gigaam-model-dir-xyz");
        try {
            GigaAmAsrEngineFactory.resolveProfile(unknownDir);
            fail("Expected IllegalArgumentException for unknown directory");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    private static File createTempDir(String prefix) throws IOException {
        File temp = File.createTempFile(prefix, "");
        if (!temp.delete() || !temp.mkdirs()) {
            throw new IOException("Could not create temp directory: " + temp);
        }
        return temp;
    }
}
