package com.akshaykadam.pixelboard.patches.gboard.features.gigaam

import com.akshaykadam.pixelboard.patches.gboard.shared.gboardPatchesExtensionCarrierPatch
import com.akshaykadam.pixelboard.patches.gboard.shared.invokeRegisters
import com.akshaykadam.pixelboard.patches.gboard.shared.isMethodReference
import com.akshaykadam.pixelboard.patches.gboard.shared.isOpcode
import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import com.akshaykadam.pixelboard.patches.gboard.shared.runtimeabi.RuntimeCallId
import com.akshaykadam.pixelboard.patches.shared.BytecodePatchContext
import com.akshaykadam.pixelboard.patches.shared.Constants.COMPATIBILITY_GBOARD
import com.akshaykadam.pixelboard.patches.shared.ExternalLabel
import com.akshaykadam.pixelboard.patches.shared.MutableClass
import com.akshaykadam.pixelboard.patches.shared.MutableMethod
import com.akshaykadam.pixelboard.patches.shared.addInstructions
import com.akshaykadam.pixelboard.patches.shared.addInstructionsWithLabels
import com.akshaykadam.pixelboard.patches.shared.bytecodePatch
import com.akshaykadam.pixelboard.patches.shared.replaceInstruction
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val LATIN_IME = "Lcom/android/inputmethod/latin/LatinIME;"
private const val INPUT_METHOD_SERVICE = "Landroid/inputmethodservice/InputMethodService;"
private const val EDITOR_INFO = "Landroid/view/inputmethod/EditorInfo;"
private const val PARCELABLE = "Landroid/os/Parcelable;"
private const val UI_THREAD_ASSERT_STRING = "Expected in UI thread, but not."
private const val KEY_CODE_TO_STRING_LABEL = "keyCode"

private data class EventKeyCodeAccess(
    val eventToKeyDataRef: MethodReference,
    val keyCodeFieldRef: String,
)

internal val gboardGigaAmDictationHookPatch = bytecodePatch(
    description = "Hook Gboard's InputMethodService lifecycle and soft-key dispatch for GigaAM v4 dictation.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        val serviceClass = findInputMethodServiceDirectSubclass() ?: return@execute
        hookLifecycle(serviceClass)
        hookEventDispatch(serviceClass)
    }
}

private fun BytecodePatchContext.findInputMethodServiceDirectSubclass(): MutableClass? {
    var current = mutableClassDefByOrNull(LATIN_IME) ?: return null
    while (true) {
        val superType = current.superclass ?: return null
        if (superType == INPUT_METHOD_SERVICE) {
            return current
        }
        current = mutableClassDefByOrNull(superType) ?: return null
    }
}

private fun hookLifecycle(serviceClass: MutableClass) {
    serviceClass.findMethod("onCreate", emptyList(), "V")?.hookAfterSuperOrEntry(
        superDefiningClass = INPUT_METHOD_SERVICE,
        superName = "onCreate",
        superParams = emptyList(),
        call = RuntimeCallId.GIGAAM_DICTATION_ON_SERVICE_CREATED,
        callRegs = "p0 .. p0",
    )
    serviceClass.findMethod("onStartInputView", listOf(EDITOR_INFO, "Z"), "V")?.hookAfterSuperOrEntry(
        superDefiningClass = INPUT_METHOD_SERVICE,
        superName = "onStartInputView",
        superParams = listOf(EDITOR_INFO, "Z"),
        call = RuntimeCallId.GIGAAM_DICTATION_ON_START_INPUT_VIEW,
        callRegs = "p0 .. p2",
    )
    serviceClass.findMethod("onFinishInputView", listOf("Z"), "V")?.hookAtEntry(
        call = RuntimeCallId.GIGAAM_DICTATION_ON_FINISH_INPUT_VIEW,
        callRegs = "p0 .. p1",
    )
    serviceClass.findMethod("onFinishInput", emptyList(), "V")?.hookAtEntry(
        call = RuntimeCallId.GIGAAM_DICTATION_ON_FINISH_INPUT,
        callRegs = "p0 .. p0",
    )
    serviceClass.findMethod("onUpdateSelection", listOf("I", "I", "I", "I", "I", "I"), "V")
        ?.hookAfterSuperOrEntry(
            superDefiningClass = INPUT_METHOD_SERVICE,
            superName = "onUpdateSelection",
            superParams = listOf("I", "I", "I", "I", "I", "I"),
            call = RuntimeCallId.GIGAAM_DICTATION_ON_UPDATE_SELECTION,
            callRegs = "p0 .. p6",
        )
    serviceClass.findMethod("onTrimMemory", listOf("I"), "V")?.hookAtEntry(
        call = RuntimeCallId.GIGAAM_DICTATION_ON_TRIM_MEMORY,
        callRegs = "p0 .. p1",
    )
    serviceClass.findMethod("onDestroy", emptyList(), "V")?.hookAtEntry(
        call = RuntimeCallId.GIGAAM_DICTATION_ON_DESTROY,
        callRegs = "p0 .. p0",
    )
}

private fun BytecodePatchContext.hookEventDispatch(serviceClass: MutableClass) {
    val dispatchMethod = serviceClass.methods.firstOrNull { method ->
        if (AccessFlags.STATIC.isSet(method.accessFlags)) return@firstOrNull false
        if (method.returnType != "V") return@firstOrNull false
        if (method.parameterTypes.size != 1) return@firstOrNull false
        val paramType = method.parameterTypes[0].toString()
        if (!paramType.startsWith("L") || paramType.startsWith("Ljava/") || paramType.startsWith("Landroid/")) {
            return@firstOrNull false
        }
        method.hasStringConstant(UI_THREAD_ASSERT_STRING)
    } ?: return

    val implementation = dispatchMethod.implementation ?: return
    val instructions = implementation.instructions
    val call = RuntimeCallId.GIGAAM_DICTATION_INTERCEPT_KEY_EVENT
    val targetRef = RuntimeAbiCatalog.abi(call).reference
    if (instructions.any { it.isMethodReference(targetRef) }) {
        return
    }

    val access = resolveEventKeyCodeAccess(dispatchMethod) ?: return
    val paramWords = 2 // p0 = service, p1 = event
    check(implementation.registerCount - paramWords >= 1) {
        "No free local register in ${dispatchMethod.definingClass}->${dispatchMethod.name}"
    }
    val p1Reg = implementation.registerCount - 1
    check(p1Reg <= 255) {
        "Event parameter register exceeds if-eqz encoding limit in ${dispatchMethod.definingClass}->${dispatchMethod.name}"
    }
    val eventToKeyDataInvoke = if (p1Reg <= 15) {
        "invoke-virtual {p1}, ${access.eventToKeyDataRef}"
    } else {
        "invoke-virtual/range {p1 .. p1}, ${access.eventToKeyDataRef}"
    }

    dispatchMethod.addInstructionsWithLabels(
        0,
        """
            if-eqz p1, :gigaam_continue
            $eventToKeyDataInvoke
            move-result-object v0
            if-eqz v0, :gigaam_continue
            iget v0, v0, ${access.keyCodeFieldRef}
            ${RuntimeCallEmitter.invoke(call, "v0")}
            move-result v0
            if-eqz v0, :gigaam_continue
            return-void
        """.trimIndent(),
        ExternalLabel("gigaam_continue", instructions.first()),
    )
}

private fun BytecodePatchContext.resolveEventKeyCodeAccess(dispatchMethod: MutableMethod): EventKeyCodeAccess? {
    val eventType = dispatchMethod.parameterTypes[0].toString()
    val instructions = dispatchMethod.implementation?.instructions ?: return null
    val eventToKeyDataRef = instructions.firstNotNullOfOrNull { inst ->
        if (!inst.isOpcode("INVOKE_VIRTUAL") && !inst.isOpcode("INVOKE_VIRTUAL_RANGE")) {
            return@firstNotNullOfOrNull null
        }
        val ref = (inst as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@firstNotNullOfOrNull null
        if (ref.definingClass != eventType || !ref.parameterTypes.isEmpty()) {
            return@firstNotNullOfOrNull null
        }
        if (!ref.returnType.startsWith("L")) {
            return@firstNotNullOfOrNull null
        }
        val returnClass = classDefByOrNull(ref.returnType) ?: return@firstNotNullOfOrNull null
        if (PARCELABLE !in returnClass.interfaces) {
            return@firstNotNullOfOrNull null
        }
        ref
    } ?: return null

    val keyDataClass = classDefByOrNull(eventToKeyDataRef.returnType) ?: return null
    val keyCodeFieldRef = resolveKeyCodeFieldRef(keyDataClass) ?: return null
    return EventKeyCodeAccess(
        eventToKeyDataRef = eventToKeyDataRef,
        keyCodeFieldRef = keyCodeFieldRef,
    )
}

private fun resolveKeyCodeFieldRef(
    keyDataClass: com.android.tools.smali.dexlib2.iface.ClassDef,
): String? {
    val toStringMethod = keyDataClass.methods.firstOrNull {
        it.name == "toString" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
    }
    val instructions = toStringMethod?.implementation?.instructions?.toList().orEmpty()
    val labelIndex = instructions.indexOfFirst { inst ->
        val text = ((inst as? ReferenceInstruction)?.reference as? StringReference)?.string
        text == KEY_CODE_TO_STRING_LABEL || text == "$KEY_CODE_TO_STRING_LABEL="
    }
    if (labelIndex >= 0) {
        // Scan forward first (common StringBuilder pattern), then backward (Guava MoreObjects helper).
        val forwardEnd = (labelIndex + 3).coerceAtMost(instructions.lastIndex)
        for (i in labelIndex + 1..forwardEnd) {
            val inst = instructions[i]
            if (inst.isOpcode("IGET")) {
                val fieldRef = (inst as? ReferenceInstruction)?.reference as? FieldReference ?: continue
                if (fieldRef.definingClass == keyDataClass.type && fieldRef.type == "I") {
                    return fieldRef.toString()
                }
            }
        }
        val backwardStart = (labelIndex - 3).coerceAtLeast(0)
        for (i in labelIndex - 1 downTo backwardStart) {
            val inst = instructions[i]
            if (inst.isOpcode("IGET")) {
                val fieldRef = (inst as? ReferenceInstruction)?.reference as? FieldReference ?: continue
                if (fieldRef.definingClass == keyDataClass.type && fieldRef.type == "I") {
                    return fieldRef.toString()
                }
            }
        }
    }

    val publicFinalIntFields = keyDataClass.fields.filter { field ->
        !AccessFlags.STATIC.isSet(field.accessFlags) &&
            AccessFlags.PUBLIC.isSet(field.accessFlags) &&
            AccessFlags.FINAL.isSet(field.accessFlags) &&
            field.type == "I"
    }
    return publicFinalIntFields.singleOrNull()?.let { field ->
        "${keyDataClass.type}->${field.name}:I"
    }
}

private fun MutableClass.findMethod(
    name: String,
    parameterTypes: List<String>,
    returnType: String,
): MutableMethod? = methods.firstOrNull {
    it.name == name &&
        it.returnType == returnType &&
        it.parameterTypes.map { param -> param.toString() } == parameterTypes
}

private fun MutableMethod.hookAtEntry(call: RuntimeCallId, callRegs: String) {
    val implementation = implementation ?: return
    val targetRef = RuntimeAbiCatalog.abi(call).reference
    if (implementation.instructions.any { it.isMethodReference(targetRef) }) {
        return
    }
    addInstructions(0, RuntimeCallEmitter.invoke(call, callRegs))
}

private fun MutableMethod.hookAfterSuperOrEntry(
    superDefiningClass: String,
    superName: String,
    superParams: List<String>,
    call: RuntimeCallId,
    callRegs: String,
) {
    val implementation = implementation ?: return
    val instructions = implementation.instructions
    val targetRef = RuntimeAbiCatalog.abi(call).reference
    if (instructions.any { it.isMethodReference(targetRef) }) {
        return
    }
    val superDescriptor = "$superDefiningClass->$superName(${superParams.joinToString("")})V"
    val superIndex = instructions.indexOfFirst {
        (it.isOpcode("INVOKE_SUPER") || it.isOpcode("INVOKE_SUPER_RANGE")) &&
            it.isMethodReference(superDescriptor)
    }
    val hookInvoke = RuntimeCallEmitter.invoke(call, callRegs)
    if (superIndex >= 0) {
        val superRegs = instructions[superIndex].invokeRegisters(superDescriptor)
            ?: error("Could not read registers for $superDescriptor in $definingClass->$name")
        val superInvoke = formatSuperInvoke(superRegs, superDescriptor)
        val exactSuperCall = RuntimeCallEmitter.invoke(call, formatRegisterExpression(superRegs))
        replaceInstruction(superIndex, superInvoke)
        addInstructions(superIndex + 1, exactSuperCall)
    } else {
        addInstructions(0, hookInvoke)
    }
}

private fun formatRegisterExpression(registers: List<Int>): String {
    require(registers.isNotEmpty()) { "Expected at least one register" }
    val contiguous = registers.zipWithNext().all { (a, b) -> b == a + 1 }
    return if (contiguous) {
        "v${registers.first()} .. v${registers.last()}"
    } else {
        registers.joinToString(", ") { "v$it" }
    }
}

private fun MutableMethod.hasStringConstant(value: String): Boolean =
    implementation?.instructions?.any { inst ->
        ((inst as? ReferenceInstruction)?.reference as? StringReference)?.string == value
    } == true

private fun formatSuperInvoke(registers: List<Int>, reference: String): String {
    val fits35c = registers.size <= 5 && registers.all { it <= 15 }
    return if (fits35c) {
        "invoke-super {${registers.joinToString(", ") { "v$it" }}}, $reference"
    } else {
        require(registers.isNotEmpty() && registers.zipWithNext().all { (a, b) -> b == a + 1 }) {
            "Registers $registers cannot be encoded as invoke-super/range for $reference"
        }
        "invoke-super/range {v${registers.first()} .. v${registers.last()}}, $reference"
    }
}
