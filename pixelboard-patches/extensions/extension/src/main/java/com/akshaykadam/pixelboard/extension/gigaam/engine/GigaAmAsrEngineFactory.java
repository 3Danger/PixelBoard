package com.akshaykadam.pixelboard.extension.gigaam.engine;

import ai.onnxruntime.OrtException;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;

import java.io.File;
import java.io.IOException;

/**
 * Factory dispatching GigaAM model directories to the matching ONNX ASR engine implementation.
 */
public final class GigaAmAsrEngineFactory {
    private GigaAmAsrEngineFactory() {
    }

    public static GigaAmAsrEngine create(File modelsDir) throws IOException, OrtException {
        GigaAmModelCatalog.ModelProfile profile = resolveProfile(modelsDir);
        switch (profile.getEngineKind()) {
            case V4_FUSED_RNNT:
                return new GigaAmV4RnntEngine(modelsDir);
            case SPLIT_RNNT:
                return new GigaAmSplitRnntEngine(modelsDir, profile);
            case CTC_SINGLE:
            case CTC_DUAL_HEAD:
                return new GigaAmCtcEngine(modelsDir, profile);
            default:
                throw new IllegalArgumentException(
                        "Unsupported GigaAM engine kind: " + profile.getEngineKind());
        }
    }

    static GigaAmModelCatalog.ModelProfile resolveProfile(File modelsDir) {
        if (modelsDir == null) {
            throw new IllegalArgumentException("modelsDir must not be null");
        }
        GigaAmModelCatalog.ModelProfile profile =
                GigaAmModelCatalog.findProfileByDirName(modelsDir.getName());
        if (profile != null) {
            return profile;
        }
        File encoderFile = new File(modelsDir, GigaAmModelCatalog.RNNT_ENCODER.getName());
        File advanceFile = new File(modelsDir, GigaAmModelCatalog.RNNT_ADVANCE.getName());
        if (encoderFile.isFile() && advanceFile.isFile()) {
            return GigaAmModelCatalog.defaultProfile();
        }
        throw new IllegalArgumentException(
                "Unknown GigaAM model directory: " + modelsDir.getName());
    }
}
