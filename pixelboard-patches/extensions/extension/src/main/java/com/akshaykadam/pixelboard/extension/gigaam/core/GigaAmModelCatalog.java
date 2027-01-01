package com.akshaykadam.pixelboard.extension.gigaam.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable catalog of all verified GigaAM ONNX models (35 profiles) and Silero VAD
 * artifacts with pinned byte sizes and SHA-256 checksums.
 */
public final class GigaAmModelCatalog {
    public static final String DEFAULT_MODEL_ID = "v4_e2e_rnnt_int8_fused";

    private static final String V4_REPO =
            "https://huggingface.co/guest363/gigaam-v4-e2e-rnnt-int8-onnx/resolve/main";
    private static final String VAD_REPO =
            "https://huggingface.co/istupakov/silero-vad-onnx/resolve/main";
    private static final String HF_BASE = "https://huggingface.co/";
    private static final String HF_RESOLVE_MAIN = "/resolve/main/";
    private static final String LEGACY_DEFAULT_DIR = "gigaam_v4_models";
    private static final String ALT_DEFAULT_DIR = "gigaam_models";
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    public enum EngineKind {
        V4_FUSED_RNNT,
        SPLIT_RNNT,
        CTC_SINGLE,
        CTC_DUAL_HEAD
    }

    public enum PreprocessorKind {
        V4_UNCENTERED_320,
        V2_CENTERED_400
    }

    public static final ModelFileSpec RNNT_ENCODER = new ModelFileSpec(
            "rnnt_encoder.onnx",
            V4_REPO + "/rnnt_encoder.onnx",
            Collections.<String>emptyList(),
            240_507_216L,
            "6c975ed5909e6ccb97263f163ee7f67386e2b6ff26f27682e131391a904ac5fe"
    );

    public static final ModelFileSpec RNNT_ADVANCE = new ModelFileSpec(
            "rnnt_advance.onnx",
            V4_REPO + "/rnnt_advance.onnx",
            Collections.<String>emptyList(),
            6_371_247L,
            "f2662f86c17474ee5d382ee5e039fa88a119aff1ffdd49612494d64eae8950ec"
    );

    public static final ModelFileSpec VOCAB = new ModelFileSpec(
            "gigaam_vocab.txt",
            V4_REPO + "/gigaam_vocab.txt",
            Collections.<String>emptyList(),
            10_995L,
            "755106f2cb7fda211a5414717b31b7984e2965d3d14e610eef3c104cafc892ac"
    );

    public static final ModelFileSpec SILERO_VAD = new ModelFileSpec(
            "silero_vad_16k_op15.onnx",
            VAD_REPO + "/silero_vad_16k_op15.onnx",
            Collections.<String>emptyList(),
            1_250_932L,
            "59892301a48e373121ff29ef512598b4e5ff7ebba1a461e05d490fb3c21b354b"
    );

    public static final List<ModelFileSpec> V4_RNNT_FILES = Collections.unmodifiableList(
            Arrays.asList(RNNT_ENCODER, RNNT_ADVANCE, VOCAB, SILERO_VAD)
    );

    public static final long TOTAL_EXPECTED_BYTES = computeTotalExpectedBytes(V4_RNNT_FILES);

    private static final List<ModelProfile> ALL_PROFILES = buildProfiles();
    private static final Map<String, ModelProfile> PROFILES_BY_ID = indexProfiles(ALL_PROFILES);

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

    public static List<ModelProfile> allProfiles() {
        return ALL_PROFILES;
    }

    public static ModelProfile defaultProfile() {
        return ALL_PROFILES.get(0);
    }

    public static ModelProfile findProfile(String id) {
        if (id == null) {
            return null;
        }
        return PROFILES_BY_ID.get(id);
    }

    public static ModelProfile resolveProfileOrDefault(String id) {
        ModelProfile found = findProfile(id);
        return found != null ? found : defaultProfile();
    }

    public static ModelProfile findProfileByDirName(String dirName) {
        if (dirName == null
                || dirName.isEmpty()
                || LEGACY_DEFAULT_DIR.equals(dirName)
                || ALT_DEFAULT_DIR.equals(dirName)) {
            return defaultProfile();
        }
        return findProfile(dirName);
    }

    private static ModelFileSpec hfSpec(String repo, String fileName, long size, String sha256) {
        return new ModelFileSpec(
                fileName,
                HF_BASE + repo + HF_RESOLVE_MAIN + fileName,
                Collections.<String>emptyList(),
                size,
                sha256
        );
    }

    private static List<ModelProfile> buildProfiles() {
        List<ModelProfile> list = Arrays.asList(
                new ModelProfile(
                        "v4_e2e_rnnt_int8_fused",
                        "GigaAM v4 E2E RNN-T (INT8, быстрая)",
                        "GigaAM v4 E2E RNN-T INT8",
                        "RU, пунктуация и регистр, объединённый декодер (рекомендуется)",
                        "",
                        EngineKind.V4_FUSED_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        RNNT_ENCODER.getName(),
                        RNNT_ADVANCE.getName(),
                        null,
                        VOCAB.getName(),
                        null,
                        10,
                        false,
                        Arrays.asList(
                                RNNT_ENCODER,
                        RNNT_ADVANCE,
                        VOCAB,
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_e2e_rnnt_int8",
                        "GigaAM v4 E2E RNN-T (INT8)",
                        "GigaAM v4 E2E RNN-T INT8",
                        "RU, пунктуация и регистр, раздельный RNN-T (компактная)",
                        "v4_e2e_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_rnnt_encoder.int8.onnx",
                        "v4_rnnt_e2e_decoder.int8.onnx",
                        "v4_rnnt_e2e_joint.int8.onnx",
                        "v4_rnnt_e2e_vocab.txt",
                        null,
                        10,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_encoder.int8.onnx", 249_687_548L, "2709bd3955d33d3f966e2ede092f957bf629010f48fbc120e3773343d8c7f922"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_decoder.int8.onnx", 2_156_695L, "8a2c5bda3f593e74edca88a63fc1fc29925a78f37ca31ec4a1183ba6449d6612"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_joint.int8.onnx", 704_031L, "b8a9206d22d64530a1ec8171f5a346da40da12f7af5d3a02d49c6fd0e4b19d03"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_vocab.txt", 9_982L, "4af4f59269ff664ea6a55838b12fa0cb5e07bd5e019202b4d38b3fbc9275e923"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_e2e_rnnt_fp16",
                        "GigaAM v4 E2E RNN-T (FP16)",
                        "GigaAM v4 E2E RNN-T FP16",
                        "RU, пунктуация и регистр, раздельный RNN-T (~0.9 ГБ RAM)",
                        "v4_e2e_rnnt_fp16",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_rnnt_encoder.fp16.onnx",
                        "v4_rnnt_e2e_decoder.fp16.onnx",
                        "v4_rnnt_e2e_joint.fp16.onnx",
                        "v4_rnnt_e2e_vocab.txt",
                        null,
                        10,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_encoder.fp16.onnx", 473_611_549L, "b2aa1f45e7ccbd414373c9e30b9dee0c2b1e87e40deb048df41bf834b1f27f96"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_decoder.fp16.onnx", 4_620_615L, "0dff58fd3ae31fb45eee39c31c4b1ceccba22af23ae86cd6363bf87596e6f0e3"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_joint.fp16.onnx", 2_724_327L, "290ab323122f1c2381168000dc89d8fd172734f1480cf6ad8887353b865bfe4c"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_vocab.txt", 9_982L, "4af4f59269ff664ea6a55838b12fa0cb5e07bd5e019202b4d38b3fbc9275e923"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_e2e_rnnt_fp32",
                        "GigaAM v4 E2E RNN-T (FP32)",
                        "GigaAM v4 E2E RNN-T FP32",
                        "RU, пунктуация и регистр, раздельный RNN-T (~1.5 ГБ RAM)",
                        "v4_e2e_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_rnnt_encoder.onnx",
                        "v4_rnnt_e2e_decoder.onnx",
                        "v4_rnnt_e2e_joint.onnx",
                        "v4_rnnt_e2e_vocab.txt",
                        null,
                        10,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_encoder.onnx", 943_176_567L, "401ab97114efab14de7e88a94a86e13e70867a38b065d1a1dd059e62bf94f26e"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_decoder.onnx", 4_620_615L, "0dff58fd3ae31fb45eee39c31c4b1ceccba22af23ae86cd6363bf87596e6f0e3"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_joint.onnx", 2_724_327L, "290ab323122f1c2381168000dc89d8fd172734f1480cf6ad8887353b865bfe4c"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_e2e_vocab.txt", 9_982L, "4af4f59269ff664ea6a55838b12fa0cb5e07bd5e019202b4d38b3fbc9275e923"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_e2e_ctc_int8",
                        "GigaAM v4 E2E CTC (INT8)",
                        "GigaAM v4 E2E CTC INT8",
                        "RU, пунктуация и регистр, быстрый CTC (компактная)",
                        "v4_e2e_ctc_int8",
                        EngineKind.CTC_DUAL_HEAD,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_ctc.int8.onnx",
                        null,
                        null,
                        "v4_ctc_e2e_vocab.txt",
                        "e2e_log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc.int8.onnx", 250_327_515L, "5e186aac1fdd2e3a0e6e94a7f80d3ba827b1c28f3a4a68d7aad96f0cf6a1fef9"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc_e2e_vocab.txt", 843L, "c6a37fab667d53c37e66835c90083808daa116c3993c5e93ce518b5a3896de6e"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_e2e_ctc_fp16",
                        "GigaAM v4 E2E CTC (FP16)",
                        "GigaAM v4 E2E CTC FP16",
                        "RU, пунктуация и регистр, быстрый CTC (~0.9 ГБ RAM)",
                        "v4_e2e_ctc_fp16",
                        EngineKind.CTC_DUAL_HEAD,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_ctc.fp16.onnx",
                        null,
                        null,
                        "v4_ctc_e2e_vocab.txt",
                        "e2e_log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc.fp16.onnx", 474_252_164L, "e30b3b1a9585dbaf50fb8ecded5f63c24ff277e64d434ff585833a65e944c39c"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc_e2e_vocab.txt", 843L, "c6a37fab667d53c37e66835c90083808daa116c3993c5e93ce518b5a3896de6e"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_e2e_ctc_fp32",
                        "GigaAM v4 E2E CTC (FP32)",
                        "GigaAM v4 E2E CTC FP32",
                        "RU, пунктуация и регистр, быстрый CTC (~1.5 ГБ RAM)",
                        "v4_e2e_ctc_fp32",
                        EngineKind.CTC_DUAL_HEAD,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_ctc.onnx",
                        null,
                        null,
                        "v4_ctc_e2e_vocab.txt",
                        "e2e_log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc.onnx", 943_816_140L, "bb3bc1f8b7fb942e45a3e2dc3238a48ff51c8a12447249dabd26e835fec58aee"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc_e2e_vocab.txt", 843L, "c6a37fab667d53c37e66835c90083808daa116c3993c5e93ce518b5a3896de6e"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_rnnt_int8",
                        "GigaAM v4 RNN-T (INT8, без пунктуации)",
                        "GigaAM v4 RNN-T INT8",
                        "RU, без пунктуации, раздельный RNN-T (компактная)",
                        "v4_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_rnnt_encoder.int8.onnx",
                        "v4_rnnt_decoder.int8.onnx",
                        "v4_rnnt_joint.int8.onnx",
                        "v4_rnnt_vocab.txt",
                        null,
                        10,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_encoder.int8.onnx", 249_687_548L, "2709bd3955d33d3f966e2ede092f957bf629010f48fbc120e3773343d8c7f922"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_decoder.int8.onnx", 2_156_695L, "2c841480f79447e91442455a0e8f67b7b141942af6f94f89d5301a2ea2e82174"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_joint.int8.onnx", 703_987L, "ee7fc8695ac57519b5b3d591feaadcf946700a3d9a16016fbec64f7187cde8e7"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_vocab.txt", 10_789L, "531ead751cc5929eb9dc5876de762c6a428139218ccd13f6eb8e2cc5be362a5e"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_rnnt_fp16",
                        "GigaAM v4 RNN-T (FP16, без пунктуации)",
                        "GigaAM v4 RNN-T FP16",
                        "RU, без пунктуации, раздельный RNN-T (~0.9 ГБ RAM)",
                        "v4_rnnt_fp16",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_rnnt_encoder.fp16.onnx",
                        "v4_rnnt_decoder.fp16.onnx",
                        "v4_rnnt_joint.fp16.onnx",
                        "v4_rnnt_vocab.txt",
                        null,
                        10,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_encoder.fp16.onnx", 473_611_549L, "b2aa1f45e7ccbd414373c9e30b9dee0c2b1e87e40deb048df41bf834b1f27f96"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_decoder.fp16.onnx", 4_620_615L, "2a4589e9d052fcbe4f61d8bf45d5e11a69461646c526fe2adb41a8c4d5ad1246"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_joint.fp16.onnx", 2_724_327L, "185f80acfc02fe10b007dbf2cfe918657d8116badecd4a970da3ea12f277c6d1"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_vocab.txt", 10_789L, "531ead751cc5929eb9dc5876de762c6a428139218ccd13f6eb8e2cc5be362a5e"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_rnnt_fp32",
                        "GigaAM v4 RNN-T (FP32, без пунктуации)",
                        "GigaAM v4 RNN-T FP32",
                        "RU, без пунктуации, раздельный RNN-T (~1.5 ГБ RAM)",
                        "v4_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_rnnt_encoder.onnx",
                        "v4_rnnt_decoder.onnx",
                        "v4_rnnt_joint.onnx",
                        "v4_rnnt_vocab.txt",
                        null,
                        10,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_encoder.onnx", 943_176_567L, "401ab97114efab14de7e88a94a86e13e70867a38b065d1a1dd059e62bf94f26e"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_decoder.onnx", 4_620_615L, "2a4589e9d052fcbe4f61d8bf45d5e11a69461646c526fe2adb41a8c4d5ad1246"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_joint.onnx", 2_724_327L, "185f80acfc02fe10b007dbf2cfe918657d8116badecd4a970da3ea12f277c6d1"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_rnnt_vocab.txt", 10_789L, "531ead751cc5929eb9dc5876de762c6a428139218ccd13f6eb8e2cc5be362a5e"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_ctc_int8",
                        "GigaAM v4 CTC (INT8, без пунктуации)",
                        "GigaAM v4 CTC INT8",
                        "RU, без пунктуации, быстрый CTC (компактная)",
                        "v4_ctc_int8",
                        EngineKind.CTC_DUAL_HEAD,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_ctc.int8.onnx",
                        null,
                        null,
                        "v4_ctc_vocab.txt",
                        "raw_log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc.int8.onnx", 250_327_515L, "5e186aac1fdd2e3a0e6e94a7f80d3ba827b1c28f3a4a68d7aad96f0cf6a1fef9"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc_vocab.txt", 333L, "97cb664d8616a79bd32cec70a928613eda6792cf135f212c81cfc954ea32d1c1"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_ctc_fp16",
                        "GigaAM v4 CTC (FP16, без пунктуации)",
                        "GigaAM v4 CTC FP16",
                        "RU, без пунктуации, быстрый CTC (~0.9 ГБ RAM)",
                        "v4_ctc_fp16",
                        EngineKind.CTC_DUAL_HEAD,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_ctc.fp16.onnx",
                        null,
                        null,
                        "v4_ctc_vocab.txt",
                        "raw_log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc.fp16.onnx", 474_252_164L, "e30b3b1a9585dbaf50fb8ecded5f63c24ff277e64d434ff585833a65e944c39c"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc_vocab.txt", 333L, "97cb664d8616a79bd32cec70a928613eda6792cf135f212c81cfc954ea32d1c1"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v4_ctc_fp32",
                        "GigaAM v4 CTC (FP32, без пунктуации)",
                        "GigaAM v4 CTC FP32",
                        "RU, без пунктуации, быстрый CTC (~1.5 ГБ RAM)",
                        "v4_ctc_fp32",
                        EngineKind.CTC_DUAL_HEAD,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v4_ctc.onnx",
                        null,
                        null,
                        "v4_ctc_vocab.txt",
                        "raw_log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc.onnx", 943_816_140L, "bb3bc1f8b7fb942e45a3e2dc3238a48ff51c8a12447249dabd26e835fec58aee"),
                        hfSpec("istupakov/gigaam-v4-onnx", "v4_ctc_vocab.txt", 333L, "97cb664d8616a79bd32cec70a928613eda6792cf135f212c81cfc954ea32d1c1"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v2_e2e_rnnt_int8",
                        "GigaAM Multilingual v2 E2E RNN-T (INT8, 0.8B)",
                        "GigaAM Multi v2 E2E RNN-T INT8",
                        "Мультиязычная (RU+EN+...), пунктуация и регистр (~1.4 ГБ RAM)",
                        "multi_v2_e2e_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_v2_rnnt_encoder.int8.onnx",
                        "multilingual_v2_rnnt_e2e_decoder.int8.onnx",
                        "multilingual_v2_rnnt_e2e_joint.int8.onnx",
                        "multilingual_v2_rnnt_e2e_vocab.txt",
                        null,
                        3,
                        true,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.int8.onnx", 796_124_069L, "dc27136594f12c6584ce9f71e24a09c915056586fb4fdcf124044fd237e3b5cf"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_decoder.int8.onnx", 5_999_257L, "962c905310387da180527fc46c5ede8b603faf8877a30a7f5e1a60236dfdb52e"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_joint.int8.onnx", 1_775_018L, "67cbbafbd22625012f25bce351add925f62cff7bfb7b73238676a5a57374cd92"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_vocab.txt", 40_401L, "0d6873073f5ba056dcd2ecd57654f27ff84c2474c7b399b6d39a9dfecdf533f1"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v2_e2e_rnnt_fp16",
                        "GigaAM Multilingual v2 E2E RNN-T (FP16, 0.8B)",
                        "GigaAM Multi v2 E2E RNN-T FP16",
                        "Мультиязычная (RU+EN+...), пунктуация и регистр (~2.5 ГБ RAM)",
                        "multi_v2_e2e_rnnt_fp16",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_v2_rnnt_encoder.fp16.onnx",
                        "multilingual_v2_rnnt_e2e_decoder.fp16.onnx",
                        "multilingual_v2_rnnt_e2e_joint.fp16.onnx",
                        "multilingual_v2_rnnt_e2e_vocab.txt",
                        null,
                        3,
                        true,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.fp16.onnx", 1_543_353_534L, "0da500223a3413d37dd16dd17312b95b7aad0637c50adce2922e0715a242d662"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_decoder.fp16.onnx", 8_463_177L, "d0fc5ba7da7ca46cf844c69efd1c1a3a2b5e41ff36fa24cf46b099871294f34c"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_joint.fp16.onnx", 6_906_577L, "0efae86c281d7211912a8c5fd56af6a02fbddb0d2e0ec1566adc406bfd81216b"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_vocab.txt", 40_401L, "0d6873073f5ba056dcd2ecd57654f27ff84c2474c7b399b6d39a9dfecdf533f1"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v2_e2e_rnnt_fp32",
                        "GigaAM Multilingual v2 E2E RNN-T (FP32, 0.8B)",
                        "GigaAM Multi v2 E2E RNN-T FP32",
                        "Мультиязычная (RU+EN+...), пунктуация и регистр (~4+ ГБ RAM)",
                        "multi_v2_e2e_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_v2_rnnt_encoder.onnx",
                        "multilingual_v2_rnnt_e2e_decoder.onnx",
                        "multilingual_v2_rnnt_e2e_joint.onnx",
                        "multilingual_v2_rnnt_e2e_vocab.txt",
                        null,
                        3,
                        true,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.onnx", 6_790_525L, "a443a5dbfea6e1766de817b6c8dc53dc168c4e3d9c55ce3096d2bc7b782476c5"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.onnx.data", 3_072_645_440L, "0e9d4dba21e0f107a0b79daa31e36284123588c0a089795406cb06cf288c2382"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_decoder.onnx", 8_463_177L, "d0fc5ba7da7ca46cf844c69efd1c1a3a2b5e41ff36fa24cf46b099871294f34c"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_joint.onnx", 6_906_577L, "0efae86c281d7211912a8c5fd56af6a02fbddb0d2e0ec1566adc406bfd81216b"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_e2e_vocab.txt", 40_401L, "0d6873073f5ba056dcd2ecd57654f27ff84c2474c7b399b6d39a9dfecdf533f1"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v2_rnnt_int8",
                        "GigaAM Multilingual v2 RNN-T (INT8, 0.8B, без пункт.)",
                        "GigaAM Multi v2 RNN-T INT8",
                        "Мультиязычная (RU+EN+...), без пунктуации (~1.4 ГБ RAM)",
                        "multi_v2_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_v2_rnnt_encoder.int8.onnx",
                        "multilingual_v2_rnnt_decoder.int8.onnx",
                        "multilingual_v2_rnnt_joint.int8.onnx",
                        "multilingual_v2_rnnt_vocab.txt",
                        null,
                        3,
                        true,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.int8.onnx", 796_124_069L, "dc27136594f12c6584ce9f71e24a09c915056586fb4fdcf124044fd237e3b5cf"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_decoder.int8.onnx", 3_439_257L, "48a0f5a4f59e8e3d1fbc906d67fcab1199e569359ed65857e25023da5800af07"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_joint.int8.onnx", 1_116_240L, "b2ba3af535d66f78ad18ef1177b873760d2c2a83e4835f17b0ca8ea4e53a90f4"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_vocab.txt", 19_337L, "8e05edeb24ce4146c7d922dc99897acc46f31be5e869206c6af85bafdc5f4577"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v2_rnnt_fp16",
                        "GigaAM Multilingual v2 RNN-T (FP16, 0.8B, без пункт.)",
                        "GigaAM Multi v2 RNN-T FP16",
                        "Мультиязычная (RU+EN+...), без пунктуации (~2.5 ГБ RAM)",
                        "multi_v2_rnnt_fp16",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_v2_rnnt_encoder.fp16.onnx",
                        "multilingual_v2_rnnt_decoder.fp16.onnx",
                        "multilingual_v2_rnnt_joint.fp16.onnx",
                        "multilingual_v2_rnnt_vocab.txt",
                        null,
                        3,
                        true,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.fp16.onnx", 1_543_353_534L, "0da500223a3413d37dd16dd17312b95b7aad0637c50adce2922e0715a242d662"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_decoder.fp16.onnx", 5_903_177L, "f666c9192ed6b656f3de9d362b786d40bb78043e339cde42831de64a841760e0"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_joint.fp16.onnx", 4_338_577L, "02dd67c05e3e099b7445fdf9842668a2758301c2e9b0d13b76ffed257b194ae4"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_vocab.txt", 19_337L, "8e05edeb24ce4146c7d922dc99897acc46f31be5e869206c6af85bafdc5f4577"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v2_rnnt_fp32",
                        "GigaAM Multilingual v2 RNN-T (FP32, 0.8B, без пункт.)",
                        "GigaAM Multi v2 RNN-T FP32",
                        "Мультиязычная (RU+EN+...), без пунктуации (~4+ ГБ RAM)",
                        "multi_v2_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_v2_rnnt_encoder.onnx",
                        "multilingual_v2_rnnt_decoder.onnx",
                        "multilingual_v2_rnnt_joint.onnx",
                        "multilingual_v2_rnnt_vocab.txt",
                        null,
                        3,
                        true,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.onnx", 6_790_525L, "a443a5dbfea6e1766de817b6c8dc53dc168c4e3d9c55ce3096d2bc7b782476c5"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_encoder.onnx.data", 3_072_645_440L, "0e9d4dba21e0f107a0b79daa31e36284123588c0a089795406cb06cf288c2382"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_decoder.onnx", 5_903_177L, "f666c9192ed6b656f3de9d362b786d40bb78043e339cde42831de64a841760e0"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_joint.onnx", 4_338_577L, "02dd67c05e3e099b7445fdf9842668a2758301c2e9b0d13b76ffed257b194ae4"),
                        hfSpec("istupakov/gigaam-multilingual-v2-onnx", "multilingual_v2_rnnt_vocab.txt", 19_337L, "8e05edeb24ce4146c7d922dc99897acc46f31be5e869206c6af85bafdc5f4577"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v1_large_ctc_int8",
                        "GigaAM Multilingual v1 Large CTC (INT8)",
                        "GigaAM Multi v1 Large CTC INT8",
                        "Мультиязычная, без пунктуации, крупная CTC (~1.1 ГБ RAM)",
                        "multi_v1_large_ctc_int8",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_large_ctc.int8.onnx",
                        null,
                        null,
                        "multilingual_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-large-ctc-onnx", "multilingual_large_ctc.int8.onnx", 591_644_782L, "b2ad9c38fc04197ba758105d33f7404fd13d977958722e0f49e3f3e22521f1c6"),
                        hfSpec("istupakov/gigaam-multilingual-large-ctc-onnx", "multilingual_vocab.txt", 393L, "4d130287892e1099fedfb3f93c4b4cf8a263151158801680b28977d1be4133f4"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v1_large_ctc_fp32",
                        "GigaAM Multilingual v1 Large CTC (FP32)",
                        "GigaAM Multi v1 Large CTC FP32",
                        "Мультиязычная, без пунктуации, крупная CTC (~3.2+ ГБ RAM)",
                        "multi_v1_large_ctc_fp32",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_large_ctc.onnx",
                        null,
                        null,
                        "multilingual_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-large-ctc-onnx", "multilingual_large_ctc.onnx", 909_828L, "4a2d22279e90648262e1259e82982f1f1f7e2c4957e187c2b68459458c92fd5f"),
                        hfSpec("istupakov/gigaam-multilingual-large-ctc-onnx", "multilingual_large_ctc.onnx.data", 2_343_837_696L, "5a7bf60fd3883a707dda19862b58a9a30777bde3e439ff76b49580da1f18b1f1"),
                        hfSpec("istupakov/gigaam-multilingual-large-ctc-onnx", "multilingual_vocab.txt", 393L, "4d130287892e1099fedfb3f93c4b4cf8a263151158801680b28977d1be4133f4"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v1_ctc_int8",
                        "GigaAM Multilingual v1 CTC (INT8)",
                        "GigaAM Multi v1 CTC INT8",
                        "Мультиязычная, без пунктуации, быстрый CTC (компактная)",
                        "multi_v1_ctc_int8",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_ctc.int8.onnx",
                        null,
                        null,
                        "multilingual_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-ctc-onnx", "multilingual_ctc.int8.onnx", 224_762_204L, "e08e27ae5669b39f0c378fae101bbbb9a80505f74f9b66719c309bf5b894a480"),
                        hfSpec("istupakov/gigaam-multilingual-ctc-onnx", "multilingual_vocab.txt", 393L, "4d130287892e1099fedfb3f93c4b4cf8a263151158801680b28977d1be4133f4"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "multi_v1_ctc_fp32",
                        "GigaAM Multilingual v1 CTC (FP32)",
                        "GigaAM Multi v1 CTC FP32",
                        "Мультиязычная, без пунктуации, быстрый CTC (~1.4 ГБ RAM)",
                        "multi_v1_ctc_fp32",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "multilingual_ctc.onnx",
                        null,
                        null,
                        "multilingual_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-multilingual-ctc-onnx", "multilingual_ctc.onnx", 885_388_622L, "8bc803289f9cb5147ee95451fd9bdba219b1ecf1ddcd59a3651177c103c9eeec"),
                        hfSpec("istupakov/gigaam-multilingual-ctc-onnx", "multilingual_vocab.txt", 393L, "4d130287892e1099fedfb3f93c4b4cf8a263151158801680b28977d1be4133f4"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_e2e_rnnt_int8",
                        "GigaAM v3 E2E RNN-T (INT8)",
                        "GigaAM v3 E2E RNN-T INT8",
                        "RU, пунктуация и регистр, RNN-T (компактная)",
                        "v3_e2e_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_e2e_rnnt_encoder.int8.onnx",
                        "v3_e2e_rnnt_decoder.int8.onnx",
                        "v3_e2e_rnnt_joint.int8.onnx",
                        "v3_e2e_rnnt_vocab.txt",
                        null,
                        3,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_encoder.int8.onnx", 224_570_477L, "4e0e076a6076cd110277e529b8ac8f32cd5297f7fbebad5341ae8ddb7d00817b"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_decoder.int8.onnx", 1_159_170L, "89014e134865615b91e037157e46e389b1271e6072460efc010ea08e61e23146"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_joint.int8.onnx", 687_791L, "ade116563dbf66e503b0994efab6b5861412743e52bf31c39fc3fffa3783d5d1"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_vocab.txt", 13_354L, "39abae20e692998290c574e606f11a9edef2902a1995463fcff63d1490cf22b7"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_e2e_rnnt_fp32",
                        "GigaAM v3 E2E RNN-T (FP32)",
                        "GigaAM v3 E2E RNN-T FP32",
                        "RU, пунктуация и регистр, RNN-T (~1.4 ГБ RAM)",
                        "v3_e2e_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_e2e_rnnt_encoder.onnx",
                        "v3_e2e_rnnt_decoder.onnx",
                        "v3_e2e_rnnt_joint.onnx",
                        "v3_e2e_rnnt_vocab.txt",
                        null,
                        3,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_encoder.onnx", 885_084_534L, "cd60b3764a832e8560ae6d3ad0b10adc1a42ffae412b9476f25620aae4f4a508"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_decoder.onnx", 4_599_910L, "7b0a16d67fd2cb37061decc93c69e364a9ab27afee3c57495d55b1c974cf7231"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_joint.onnx", 2_712_896L, "602ff7017a93311aad34df1437c8d7f49911353c13d6eae7a6ee7b041339465c"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_rnnt_vocab.txt", 13_354L, "39abae20e692998290c574e606f11a9edef2902a1995463fcff63d1490cf22b7"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_e2e_ctc_int8",
                        "GigaAM v3 E2E CTC (INT8)",
                        "GigaAM v3 E2E CTC INT8",
                        "RU, пунктуация и регистр, быстрый CTC (компактная)",
                        "v3_e2e_ctc_int8",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_e2e_ctc.int8.onnx",
                        null,
                        null,
                        "v3_e2e_ctc_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_ctc.int8.onnx", 224_893_347L, "2e3fcb7a7b66030336fd10c2fcfb033bd1dc7e1bf238fe5cfd83b1d0cfc9d28e"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_ctc_vocab.txt", 2_007L, "142de7570b3de5b3035ce111a89c228e80e6085273731d944093ddf24fa539cd"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_e2e_ctc_fp32",
                        "GigaAM v3 E2E CTC (FP32)",
                        "GigaAM v3 E2E CTC FP32",
                        "RU, пунктуация и регистр, быстрый CTC (~1.4 ГБ RAM)",
                        "v3_e2e_ctc_fp32",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_e2e_ctc.onnx",
                        null,
                        null,
                        "v3_e2e_ctc_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_ctc.onnx", 885_950_079L, "377701bd33568f4733feec2db5b2dc12544fd09a5a5dfa69ccf55d161f84027a"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_e2e_ctc_vocab.txt", 2_007L, "142de7570b3de5b3035ce111a89c228e80e6085273731d944093ddf24fa539cd"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_rnnt_int8",
                        "GigaAM v3 RNN-T (INT8, без пунктуации)",
                        "GigaAM v3 RNN-T INT8",
                        "RU, без пунктуации, RNN-T (компактная)",
                        "v3_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_rnnt_encoder.int8.onnx",
                        "v3_rnnt_decoder.int8.onnx",
                        "v3_rnnt_joint.int8.onnx",
                        "v3_vocab.txt",
                        null,
                        3,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_rnnt_encoder.int8.onnx", 224_570_473L, "fee39808a937beb46e870bb45c306e89e587f5b57db85c6c7627adcd30b767b8"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_rnnt_decoder.int8.onnx", 842_048L, "b9ad90cf00a5619d7fe23b054d307406d8ab37b4b1556857690a65c2aba36c30"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_rnnt_joint.int8.onnx", 366_698L, "343e49187edf9afce666b8e37e43b976a67861723d113bdc59e79ec5be796491"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_rnnt_fp32",
                        "GigaAM v3 RNN-T (FP32, без пунктуации)",
                        "GigaAM v3 RNN-T FP32",
                        "RU, без пунктуации, RNN-T (~1.4 ГБ RAM)",
                        "v3_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_rnnt_encoder.onnx",
                        "v3_rnnt_decoder.onnx",
                        "v3_rnnt_joint.onnx",
                        "v3_vocab.txt",
                        null,
                        3,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_rnnt_encoder.onnx", 885_084_534L, "7ae7509c3f1128369564df0b00e2ee4950adf539de2392ac5c800a5bc04c7132"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_rnnt_decoder.onnx", 3_331_429L, "443c3b7bd42b453611618135d6b1e7d9467e5dd97c8a68501da4aa355750c0da"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_rnnt_joint.onnx", 1_440_448L, "fd1d02f45c2ad3d6b67cc149811ad794ab4b020ed49a0a9e2790a8619d1cddd8"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_ctc_int8",
                        "GigaAM v3 CTC (INT8, без пунктуации)",
                        "GigaAM v3 CTC INT8",
                        "RU, без пунктуации, быстрый CTC (компактная)",
                        "v3_ctc_int8",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_ctc.int8.onnx",
                        null,
                        null,
                        "v3_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_ctc.int8.onnx", 224_721_181L, "ceb61454e2e1a2dec5872cbac1de0fe0a4271d1148f6b26b5bda53ff30a12acd"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v3_ctc_fp32",
                        "GigaAM v3 CTC (FP32, без пунктуации)",
                        "GigaAM v3 CTC FP32",
                        "RU, без пунктуации, быстрый CTC (~1.4 ГБ RAM)",
                        "v3_ctc_fp32",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V4_UNCENTERED_320,
                        "v3_ctc.onnx",
                        null,
                        null,
                        "v3_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v3-onnx", "v3_ctc.onnx", 885_264_128L, "1fb978d4f41e1334003fae9d29f2d9844d4132315a90553a4b986839051ba9d3"),
                        hfSpec("istupakov/gigaam-v3-onnx", "v3_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v2_rnnt_int8",
                        "GigaAM v2 RNN-T (INT8, без пунктуации)",
                        "GigaAM v2 RNN-T INT8",
                        "RU, без пунктуации, RNN-T, 400-точечный FFT (компактная)",
                        "v2_rnnt_int8",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V2_CENTERED_400,
                        "v2_rnnt_encoder.int8.onnx",
                        "v2_rnnt_decoder.int8.onnx",
                        "v2_rnnt_joint.int8.onnx",
                        "v2_vocab.txt",
                        null,
                        3,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v2-onnx", "v2_rnnt_encoder.int8.onnx", 236_313_818L, "80359e3ad7a1ed6b6efa0d8c3b9b691c2fa03fe24e10322bf1d035d4c7fb18f6"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_rnnt_decoder.int8.onnx", 842_048L, "25accdabb8c1be81faf2aaf6ce955c09517d4ece9a25d79a113c752a2944a35a"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_rnnt_joint.int8.onnx", 366_697L, "08fe338627f75f1845d30505fc8f6dc01b080589d3f9475d71806e02acab09f8"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v2_rnnt_fp32",
                        "GigaAM v2 RNN-T (FP32, без пунктуации)",
                        "GigaAM v2 RNN-T FP32",
                        "RU, без пунктуации, RNN-T, 400-точечный FFT (~1.5 ГБ RAM)",
                        "v2_rnnt_fp32",
                        EngineKind.SPLIT_RNNT,
                        PreprocessorKind.V2_CENTERED_400,
                        "v2_rnnt_encoder.onnx",
                        "v2_rnnt_decoder.onnx",
                        "v2_rnnt_joint.onnx",
                        "v2_vocab.txt",
                        null,
                        3,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v2-onnx", "v2_rnnt_encoder.onnx", 932_470_642L, "cc2fad82c303987019bd02751b2c365d8916a3187cb06308fd19620865a403d6"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_rnnt_decoder.onnx", 3_331_429L, "ac4e46296ba582dc6ba53ec053ddd8c938bf59f9e4ee5b8299ed52f84877b58b"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_rnnt_joint.onnx", 1_440_448L, "a3bfc483a7778a3eca08b40c7bf55e2c37a1611de7b7624b9ce48805a2925071"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v2_ctc_int8",
                        "GigaAM v2 CTC (INT8, без пунктуации)",
                        "GigaAM v2 CTC INT8",
                        "RU, без пунктуации, быстрый CTC, 400-точечный FFT (компактная)",
                        "v2_ctc_int8",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V2_CENTERED_400,
                        "v2_ctc.int8.onnx",
                        null,
                        null,
                        "v2_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v2-onnx", "v2_ctc.int8.onnx", 236_457_697L, "0f7dde6decff0160974e8783621e8ad7cf061d6ccdea8d01489767c13ab651ba"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                ),
                new ModelProfile(
                        "v2_ctc_fp32",
                        "GigaAM v2 CTC (FP32, без пунктуации)",
                        "GigaAM v2 CTC FP32",
                        "RU, без пунктуации, быстрый CTC, 400-точечный FFT (~1.5 ГБ RAM)",
                        "v2_ctc_fp32",
                        EngineKind.CTC_SINGLE,
                        PreprocessorKind.V2_CENTERED_400,
                        "v2_ctc.onnx",
                        null,
                        null,
                        "v2_vocab.txt",
                        "log_probs",
                        0,
                        false,
                        Arrays.asList(
                                hfSpec("istupakov/gigaam-v2-onnx", "v2_ctc.onnx", 932_644_959L, "d5a0d1b5b6ea9c8b86f194682d48b19304324cb73380b28424bc6370250dd146"),
                        hfSpec("istupakov/gigaam-v2-onnx", "v2_vocab.txt", 198L, "a9143c30844d3c0bee3e9e927e4084774eb1b9eeaafc473b2c4521e4911a7c07"),
                        SILERO_VAD
                        )
                )
        );
        return Collections.unmodifiableList(list);
    }

    private static Map<String, ModelProfile> indexProfiles(List<ModelProfile> profiles) {
        Map<String, ModelProfile> map = new LinkedHashMap<String, ModelProfile>();
        for (ModelProfile profile : profiles) {
            map.put(profile.getId(), profile);
        }
        return Collections.unmodifiableMap(map);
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

    /**
     * Immutable specification for a selectable GigaAM model profile (engine, preprocessor,
     * file layout, and expected artifacts including Silero VAD).
     */
    public static final class ModelProfile {
        private final String id;
        private final String displayName;
        private final String shortName;
        private final String description;
        private final String subdirName;
        private final EngineKind engineKind;
        private final PreprocessorKind preprocessorKind;
        private final String encoderFileName;
        private final String decoderFileName;
        private final String jointFileName;
        private final String vocabFileName;
        private final String ctcOutputName;
        private final int maxTokensPerStep;
        private final boolean requiresLanguageVector;
        private final List<ModelFileSpec> files;
        private final long totalExpectedBytes;

        public ModelProfile(
                String id,
                String displayName,
                String shortName,
                String description,
                String subdirName,
                EngineKind engineKind,
                PreprocessorKind preprocessorKind,
                String encoderFileName,
                String decoderFileName,
                String jointFileName,
                String vocabFileName,
                String ctcOutputName,
                int maxTokensPerStep,
                boolean requiresLanguageVector,
                List<ModelFileSpec> files
        ) {
            if (isBlank(id)) {
                throw new IllegalArgumentException("Model profile id must not be blank");
            }
            if (isBlank(displayName)) {
                throw new IllegalArgumentException("Model profile displayName must not be blank: " + id);
            }
            if (isBlank(shortName)) {
                throw new IllegalArgumentException("Model profile shortName must not be blank: " + id);
            }
            if (subdirName == null) {
                throw new IllegalArgumentException("Model profile subdirName must not be null: " + id);
            }
            if (!subdirName.isEmpty()
                    && (subdirName.indexOf('/') >= 0
                            || subdirName.indexOf('\\') >= 0
                            || ".".equals(subdirName)
                            || "..".equals(subdirName))) {
                throw new IllegalArgumentException("Invalid model profile subdirName: " + subdirName);
            }
            if (engineKind == null) {
                throw new IllegalArgumentException("Model profile engineKind must not be null: " + id);
            }
            if (preprocessorKind == null) {
                throw new IllegalArgumentException("Model profile preprocessorKind must not be null: " + id);
            }
            if (isBlank(encoderFileName)) {
                throw new IllegalArgumentException("Model profile encoderFileName must not be blank: " + id);
            }
            if (isBlank(vocabFileName)) {
                throw new IllegalArgumentException("Model profile vocabFileName must not be blank: " + id);
            }
            if (files == null || files.isEmpty()) {
                throw new IllegalArgumentException("Model profile files must not be empty: " + id);
            }
            this.id = id;
            this.displayName = displayName;
            this.shortName = shortName;
            this.description = description != null ? description : "";
            this.subdirName = subdirName;
            this.engineKind = engineKind;
            this.preprocessorKind = preprocessorKind;
            this.encoderFileName = encoderFileName;
            this.decoderFileName = decoderFileName;
            this.jointFileName = jointFileName;
            this.vocabFileName = vocabFileName;
            this.ctcOutputName = ctcOutputName;
            this.maxTokensPerStep = maxTokensPerStep;
            this.requiresLanguageVector = requiresLanguageVector;
            this.files = Collections.unmodifiableList(new ArrayList<ModelFileSpec>(files));
            this.totalExpectedBytes = computeTotalExpectedBytes(this.files);
        }

        public String getId() {
            return id;
        }

        public String getDisplayName() {
            return displayName;
        }

        public String getShortName() {
            return shortName;
        }

        public String getDescription() {
            return description;
        }

        public String getSubdirName() {
            return subdirName;
        }

        public EngineKind getEngineKind() {
            return engineKind;
        }

        public PreprocessorKind getPreprocessorKind() {
            return preprocessorKind;
        }

        public String getEncoderFileName() {
            return encoderFileName;
        }

        public String getDecoderFileName() {
            return decoderFileName;
        }

        public String getJointFileName() {
            return jointFileName;
        }

        public String getVocabFileName() {
            return vocabFileName;
        }

        public String getCtcOutputName() {
            return ctcOutputName;
        }

        public int getMaxTokensPerStep() {
            return maxTokensPerStep;
        }

        public boolean isRequiresLanguageVector() {
            return requiresLanguageVector;
        }

        public List<ModelFileSpec> getFiles() {
            return files;
        }

        public long getTotalExpectedBytes() {
            return totalExpectedBytes;
        }

        public boolean isDefault() {
            return DEFAULT_MODEL_ID.equals(id);
        }

        public ModelFileSpec findFileByName(String name) {
            if (name == null) {
                return null;
            }
            for (ModelFileSpec spec : files) {
                if (spec.getName().equals(name)) {
                    return spec;
                }
            }
            return null;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ModelProfile)) {
                return false;
            }
            ModelProfile that = (ModelProfile) other;
            return id.equals(that.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }

        @Override
        public String toString() {
            return "ModelProfile(id=" + id + ", engineKind=" + engineKind
                    + ", totalExpectedBytes=" + totalExpectedBytes + ")";
        }
    }
}
