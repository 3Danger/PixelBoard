package com.akshaykadam.pixelboard.patches.gboard.features.gigaam

import com.akshaykadam.pixelboard.patches.shared.Constants.COMPATIBILITY_GBOARD
import com.akshaykadam.pixelboard.patches.shared.resourcePatch

private val ONNX_NATIVE_LIBS = listOf(
    "native-libs/arm64-v8a/libonnxruntime.so" to "lib/arm64-v8a/libonnxruntime.so",
    "native-libs/arm64-v8a/libonnxruntime4j_jni.so" to "lib/arm64-v8a/libonnxruntime4j_jni.so",
)

internal val gboardGigaAmNativeLibsResourcePatch = resourcePatch(
    description = "Bundle arm64-v8a ONNX Runtime native libraries for offline GigaAM v4 dictation.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)

    execute {
        val classLoader = object {}.javaClass.classLoader
            ?: error("Could not resolve class loader for bundled ONNX Runtime native libraries")
        for ((resourcePath, targetPath) in ONNX_NATIVE_LIBS) {
            val bytes = classLoader.getResourceAsStream(resourcePath)?.use { stream ->
                stream.readBytes()
            } ?: error("Bundled native library resource not found: $resourcePath")
            check(bytes.isNotEmpty()) {
                "Bundled native library resource is empty: $resourcePath"
            }
            val targetFile = get(targetPath, false)
            targetFile.parentFile?.mkdirs()
            targetFile.writeBytes(bytes)
        }
    }
}
