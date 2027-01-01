package com.akshaykadam.pixelboard.patches.gboard.features.gigaam

import com.akshaykadam.pixelboard.patches.gboard.shared.childElements
import com.akshaykadam.pixelboard.patches.gboard.shared.ensureManifestComponent
import com.akshaykadam.pixelboard.patches.gboard.shared.manifestAndroidAttribute
import com.akshaykadam.pixelboard.patches.gboard.shared.setManifestAndroidAttribute
import com.akshaykadam.pixelboard.patches.shared.Constants.COMPATIBILITY_GBOARD
import com.akshaykadam.pixelboard.patches.shared.resourcePatch

private val ONNX_NATIVE_LIBS = listOf(
    "native-libs/arm64-v8a/libonnxruntime.so" to "lib/arm64-v8a/libonnxruntime.so",
    "native-libs/arm64-v8a/libonnxruntime4j_jni.so" to "lib/arm64-v8a/libonnxruntime4j_jni.so",
)

private const val GIGAAM_INFERENCE_SERVICE_CLASS =
    "com.akshaykadam.pixelboard.extension.gigaam.engine.GigaAmInferenceService"
private const val GIGAAM_INFERENCE_PROCESS = ":gigaam"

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

        document("AndroidManifest.xml").use { manifestDoc ->
            val manifest = manifestDoc.documentElement
            val application = manifest.childElements("application").firstOrNull()
                ?: error("Could not find application element in AndroidManifest.xml")
            val service = ensureManifestComponent(
                manifestDoc,
                application,
                "service",
                GIGAAM_INFERENCE_SERVICE_CLASS,
            )
            service.setManifestAndroidAttribute("exported", "false")
            service.setManifestAndroidAttribute("process", GIGAAM_INFERENCE_PROCESS)

            // When <application> declares a <processes> allowlist (e.g. Gboard 18.8.4 on Android 17),
            // PackageManager rejects installation with INSTALL_FAILED_PROCESS_NOT_DEFINED unless
            // ":gigaam" is also registered inside <processes>.
            application.childElements("processes").firstOrNull()?.let { processesElement ->
                val existingProcess = processesElement.childElements("process").firstOrNull {
                    it.manifestAndroidAttribute("process") == GIGAAM_INFERENCE_PROCESS
                }
                if (existingProcess == null) {
                    val processElement = manifestDoc.createElement("process")
                    processElement.setManifestAndroidAttribute("process", GIGAAM_INFERENCE_PROCESS)
                    processesElement.appendChild(processElement)
                }
            }
        }
    }
}
