package com.akshaykadam.pixelboard.extension.gigaam.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable catalog of verified GigaAM v4 e2e RNN-T and Silero VAD artifacts
 * with pinned byte sizes and SHA-256 checksums.
 */
public final class GigaAmModelCatalog {
    private static final String V4_REPO =
            "https://huggingface.co/guest363/gigaam-v4-e2e-rnnt-int8-onnx/resolve/main";
    private static final String VAD_REPO =
            "https://huggingface.co/istupakov/silero-vad-onnx/resolve/main";
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    public static final ModelFileSpec RNNT_ENCODER = new ModelFileSpec(
            "rnnt_encoder.onnx",
            V4_REPO + "/rnnt_encoder.onnx",
            Collections.emptyList(),
            240_507_216L,
            "6c975ed5909e6ccb97263f163ee7f67386e2b6ff26f27682e131391a904ac5fe"
    );

    public static final ModelFileSpec RNNT_ADVANCE = new ModelFileSpec(
            "rnnt_advance.onnx",
            V4_REPO + "/rnnt_advance.onnx",
            Collections.emptyList(),
            6_371_247L,
            "f2662f86c17474ee5d382ee5e039fa88a119aff1ffdd49612494d64eae8950ec"
    );

    public static final ModelFileSpec VOCAB = new ModelFileSpec(
            "gigaam_vocab.txt",
            V4_REPO + "/gigaam_vocab.txt",
            Collections.emptyList(),
            10_995L,
            "755106f2cb7fda211a5414717b31b7984e2965d3d14e610eef3c104cafc892ac"
    );

    public static final ModelFileSpec SILERO_VAD = new ModelFileSpec(
            "silero_vad_16k_op15.onnx",
            VAD_REPO + "/silero_vad_16k_op15.onnx",
            Collections.emptyList(),
            1_250_932L,
            "59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b"
    );

    public static final List<ModelFileSpec> V4_RNNT_FILES = Collections.unmodifiableList(
            Arrays.asList(RNNT_ENCODER, RNNT_ADVANCE, VOCAB, SILERO_VAD)
    );

    public static final long TOTAL_EXPECTED_BYTES = computeTotalExpectedBytes(V4_RNNT_FILES);

    private GigaAmModelCatalog() {
    }

    public static ModelFileSpec findByName(String name) {
        if (name == null) {
            return null;
        }
        for (ModelFileSpec spec : V4_RNNT_FILES) {
            if (spec.getName().equals(name)) {
                return spec;
            }
        }
        return null;
    }

    private static long computeTotalExpectedBytes(List<ModelFileSpec> specs) {
        long total = 0L;
        for (ModelFileSpec spec : specs) {
            total += spec.getExpectedBytes();
        }
        return total;
    }

    private static boolean isBlank(String value) {
        if (value == null || value.isEmpty()) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isWhitespace(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Immutable specification for a single downloadable/verified model artifact.
     */
    public static final class ModelFileSpec {
        private final String name;
        private final String url;
        private final List<String> fallbackUrls;
        private final List<String> allCandidateUrls;
        private final long expectedBytes;
        private final String sha256;

        public ModelFileSpec(
                String name,
                String url,
                List<String> fallbackUrls,
                long expectedBytes,
                String sha256
        ) {
            if (isBlank(name)) {
                throw new IllegalArgumentException("Model file name must not be blank");
            }
            if (name.indexOf('/') >= 0
                    || name.indexOf('\\') >= 0
                    || ".".equals(name)
                    || "..".equals(name)) {
                throw new IllegalArgumentException("Model file name must be a plain file name: " + name);
            }
            if (isBlank(url)) {
                throw new IllegalArgumentException("Model file URL must not be blank: " + name);
            }
            List<String> copiedFallbacks = new ArrayList<String>();
            if (fallbackUrls != null) {
                for (String fallbackUrl : fallbackUrls) {
                    if (isBlank(fallbackUrl)) {
                        throw new IllegalArgumentException("Fallback URLs must not be blank: " + name);
                    }
                    copiedFallbacks.add(fallbackUrl);
                }
            }
            if (expectedBytes <= 0L) {
                throw new IllegalArgumentException("Model file expectedBytes must be positive: " + name);
            }
            if (sha256 == null || !SHA256_HEX_PATTERN.matcher(sha256).matches()) {
                throw new IllegalArgumentException(
                        "Model file sha256 must be 64 hex characters: " + name
                );
            }
            this.name = name;
            this.url = url;
            this.fallbackUrls = Collections.unmodifiableList(copiedFallbacks);
            List<String> candidates = new ArrayList<String>(1 + copiedFallbacks.size());
            candidates.add(url);
            candidates.addAll(copiedFallbacks);
            this.allCandidateUrls = Collections.unmodifiableList(candidates);
            this.expectedBytes = expectedBytes;
            this.sha256 = sha256;
        }

        public String getName() {
            return name;
        }

        public String getUrl() {
            return url;
        }

        public List<String> getFallbackUrls() {
            return fallbackUrls;
        }

        public long getExpectedBytes() {
            return expectedBytes;
        }

        public String getSha256() {
            return sha256;
        }

        public List<String> allCandidateUrls() {
            return allCandidateUrls;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ModelFileSpec)) {
                return false;
            }
            ModelFileSpec that = (ModelFileSpec) other;
            return expectedBytes == that.expectedBytes
                    && name.equals(that.name)
                    && url.equals(that.url)
                    && fallbackUrls.equals(that.fallbackUrls)
                    && sha256.equals(that.sha256);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, url, fallbackUrls, expectedBytes, sha256);
        }

        @Override
        public String toString() {
            return "ModelFileSpec(name=" + name + ", expectedBytes=" + expectedBytes + ")";
        }
    }
}
