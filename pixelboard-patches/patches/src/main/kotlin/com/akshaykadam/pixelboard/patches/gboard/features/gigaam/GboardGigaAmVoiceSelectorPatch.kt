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
import com.akshaykadam.pixelboard.patches.shared.MutableMethod
import com.akshaykadam.pixelboard.patches.shared.addInstructions
import com.akshaykadam.pixelboard.patches.shared.addInstructionsWithLabels
import com.akshaykadam.pixelboard.patches.shared.bytecodePatch
import com.akshaykadam.pixelboard.patches.shared.replaceInstruction
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val VOICE_SETTINGS_FRAGMENT =
    "Lcom/google/android/apps/inputmethod/latin/preference/VoiceSettingsFragment;"
private const val CUSTOM_SELECTOR_PREF =
    "Lcom/google/android/libraries/inputmethod/preferencewidgets/CustomSelectorWithWidgetPreference;"
private const val TWO_STATE_PREF = "Landroidx/preference/TwoStatePreference;"
private const val ANDROID_CONTEXT = "Landroid/content/Context;"
private const val SETUP_UNIFIED_LAYOUT_LOG = "setupUnifiedLayout"
private const val MIN_RESOURCE_ID = 0x7f000000

private data class OfficialPrefInfo(
    val enableJetsonResId: Int,
    val prefStoreClass: String,
)

private data class MethodKey(
    val definingClass: String,
    val name: String,
    val parameterTypes: List<String>,
    val returnType: String,
)

private data class IndexedCast(
    val index: Int,
    val register: Int,
)

private data class SetCheckedCall(
    val index: Int,
    val reference: MethodReference,
    val registers: List<Int>,
)

internal val gboardGigaAmVoiceSelectorPatch = bytecodePatch(
    description = "Add offline GigaAM v4 selector option to Gboard VoiceSettingsFragment.",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardPatchesExtensionCarrierPatch)

    execute {
        val fragmentClass = mutableClassDefByOrNull(VOICE_SETTINGS_FRAGMENT) ?: return@execute
        val selectionWriteEntry = fragmentClass.methods.firstNotNullOfOrNull { method ->
            val matchesShape = method.returnType == "V" &&
                method.parameterTypes.size == 4 &&
                method.parameterTypes[0].toString() == "Z" &&
                method.parameterTypes[2].toString() == CUSTOM_SELECTOR_PREF &&
                method.parameterTypes[3].toString() == CUSTOM_SELECTOR_PREF
            if (!matchesShape) {
                return@firstNotNullOfOrNull null
            }
            val prefInfo = extractOfficialPrefInfo(method) ?: return@firstNotNullOfOrNull null
            method to prefInfo
        } ?: return@execute

        val (selectionWrite, officialPrefInfo) = selectionWriteEntry
        hookSelectionWrite(selectionWrite)

        val setupUnified = fragmentClass.methods.firstOrNull { method ->
            method.returnType == "V" &&
                method.parameterTypes.isEmpty() &&
                !AccessFlags.STATIC.isSet(method.accessFlags) &&
                method.containsString(SETUP_UNIFIED_LAYOUT_LOG)
        }
        if (setupUnified != null) {
            hookSetupUnifiedLayout(setupUnified)
        }

        hookRamblerSelectionGates(officialPrefInfo)
    }
}

private fun extractOfficialPrefInfo(selectionWrite: MutableMethod): OfficialPrefInfo? {
    val instructions = selectionWrite.implementation?.instructions?.toList() ?: return null
    for (index in instructions.indices) {
        val inst = instructions[index]
        if (!inst.isOpcode("INVOKE_VIRTUAL") && !inst.isOpcode("INVOKE_VIRTUAL_RANGE")) {
            continue
        }
        val ref = (inst as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (ref.parameterTypes.map { it.toString() } != listOf("I", "Z") || ref.returnType != "V") {
            continue
        }
        val regs = inst.invokeRegisters(ref.toString()) ?: continue
        if (regs.size != 3) continue
        val resId = traceConstIntLiteral(instructions, index - 1, regs[1]) ?: continue
        if (resId >= MIN_RESOURCE_ID) {
            return OfficialPrefInfo(enableJetsonResId = resId, prefStoreClass = ref.definingClass)
        }
    }
    return null
}

private fun traceConstIntLiteral(
    instructions: List<Instruction>,
    startIndex: Int,
    initialRegister: Int,
): Int? {
    var trackedRegister = initialRegister
    for (i in startIndex downTo 0) {
        val inst = instructions[i]
        if (!inst.overwritesRegister(trackedRegister)) {
            continue
        }
        if (inst is NarrowLiteralInstruction &&
            (inst.isOpcode("CONST") ||
                inst.isOpcode("CONST_4") ||
                inst.isOpcode("CONST_16") ||
                inst.isOpcode("CONST_HIGH16"))
        ) {
            return inst.narrowLiteral
        }
        if (inst is TwoRegisterInstruction &&
            (inst.isOpcode("MOVE") || inst.isOpcode("MOVE_FROM16") || inst.isOpcode("MOVE_16"))
        ) {
            trackedRegister = inst.registerB
            continue
        }
        return null
    }
    return null
}

private fun hookSelectionWrite(method: MutableMethod) {
    val call = RuntimeCallId.GIGAAM_VOICE_SETTINGS_ON_OFFICIAL_SELECTION_WRITTEN
    val implementation = method.implementation ?: return
    val targetRef = RuntimeAbiCatalog.abi(call).reference
    if (implementation.instructions.any { it.isMethodReference(targetRef) }) {
        return
    }
    // Hook at entry before Gboard flips the boolean parameter via xor-int for the Standard row.
    val isStatic = AccessFlags.STATIC.isSet(method.accessFlags)
    if (isStatic) {
        val paramWords = 4
        val localCount = implementation.registerCount - paramWords
        check(localCount >= 1) {
            "No free local register in static ${method.definingClass}->${method.name}"
        }
        check(implementation.registerCount <= 16) {
            "Parameter registers exceed invoke-35c limit in ${method.definingClass}->${method.name}"
        }
        method.addInstructions(
            0,
            """
                const/4 v0, 0x0
                ${RuntimeCallEmitter.invoke(call, "v0, p0, p2, p3")}
            """.trimIndent(),
        )
    } else {
        check(implementation.registerCount <= 16) {
            "Parameter registers exceed invoke-35c limit in ${method.definingClass}->${method.name}"
        }
        method.addInstructions(0, RuntimeCallEmitter.invoke(call, "p0, p1, p3, p4"))
    }
}

private fun hookSetupUnifiedLayout(method: MutableMethod) {
    val call = RuntimeCallId.GIGAAM_VOICE_SETTINGS_ON_SETUP_UNIFIED
    val implementation = method.implementation ?: return
    val instructions = implementation.instructions.toList()
    val targetRef = RuntimeAbiCatalog.abi(call).reference
    if (instructions.any { it.isMethodReference(targetRef) }) {
        return
    }

    val selectorCasts = instructions.mapIndexedNotNull { index, inst ->
        if (!inst.isOpcode("CHECK_CAST")) return@mapIndexedNotNull null
        val typeRef = (inst as? ReferenceInstruction)?.reference as? TypeReference
            ?: return@mapIndexedNotNull null
        if (typeRef.type != CUSTOM_SELECTOR_PREF) return@mapIndexedNotNull null
        val reg = (inst as? OneRegisterInstruction)?.registerA ?: return@mapIndexedNotNull null
        IndexedCast(index = index, register = reg)
    }
    check(selectorCasts.size >= 2) {
        "Expected two CustomSelectorWithWidgetPreference casts in ${method.definingClass}->${method.name}"
    }
    val ramblerCast = selectorCasts[0]
    val standardCast = selectorCasts[1]
    val ramblerReg = ramblerCast.register
    val standardReg = standardCast.register
    check(ramblerReg != standardReg) {
        "Rambler and Standard preference registers collapsed in ${method.definingClass}->${method.name}"
    }

    // Wait until each pair of TwoStatePreference.setChecked(boolean) calls completes so
    // p0/rambler/standard are guaranteed non-null, initialized, and overridden cleanly.
    val setCheckedCalls = instructions.mapIndexedNotNull { index, inst ->
        if (!inst.isOpcode("INVOKE_VIRTUAL") && !inst.isOpcode("INVOKE_VIRTUAL_RANGE")) {
            return@mapIndexedNotNull null
        }
        val ref = (inst as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@mapIndexedNotNull null
        if (ref.definingClass != TWO_STATE_PREF ||
            ref.parameterTypes.map { it.toString() } != listOf("Z") ||
            ref.returnType != "V"
        ) {
            return@mapIndexedNotNull null
        }
        val regs = inst.invokeRegisters(ref.toString()) ?: return@mapIndexedNotNull null
        SetCheckedCall(index = index, reference = ref, registers = regs)
    }
    check(setCheckedCalls.size >= 2 && setCheckedCalls.size % 2 == 0) {
        "Expected an even number (>= 2) of TwoStatePreference setChecked calls in " +
            "${method.definingClass}->${method.name}, found ${setCheckedCalls.size}"
    }

    val thisReg = implementation.registerCount - 1
    check(thisReg <= 15 && ramblerReg <= 15 && standardReg <= 15) {
        "Setup registers exceed invoke-35c limit in ${method.definingClass}->${method.name}: " +
            "this=v$thisReg rambler=v$ramblerReg standard=v$standardReg"
    }

    val injectionTargets = setCheckedCalls.chunked(2).map { pair ->
        val first = pair[0]
        val second = pair[1]
        check(first.registers.firstOrNull() == ramblerReg && second.registers.firstOrNull() == standardReg) {
            "TwoStatePreference checked targets do not match selector casts in " +
                "${method.definingClass}->${method.name}"
        }
        verifyRegistersLive(
            instructions = instructions,
            methodName = "${method.definingClass}->${method.name}",
            thisReg = thisReg,
            ramblerCastIndex = ramblerCast.index,
            ramblerReg = ramblerReg,
            standardCastIndex = standardCast.index,
            standardReg = standardReg,
            targetIndex = second.index,
        )
        second
    }

    val hookInvoke = RuntimeCallEmitter.invoke(call, "v$thisReg, v$ramblerReg, v$standardReg")
    injectionTargets.sortedByDescending { it.index }.forEach { target ->
        val originalInvoke = formatInvoke("invoke-virtual", target.registers, target.reference.toString())
        method.replaceInstruction(target.index, originalInvoke)
        method.addInstructions(target.index + 1, hookInvoke)
    }
}

private fun verifyRegistersLive(
    instructions: List<Instruction>,
    methodName: String,
    thisReg: Int,
    ramblerCastIndex: Int,
    ramblerReg: Int,
    standardCastIndex: Int,
    standardReg: Int,
    targetIndex: Int,
) {
    for (i in 0..targetIndex) {
        check(!instructions[i].overwritesRegister(thisReg)) {
            "this register v$thisReg overwritten at instruction $i before $targetIndex in $methodName"
        }
    }
    for (i in (ramblerCastIndex + 1)..targetIndex) {
        check(!instructions[i].overwritesRegister(ramblerReg)) {
            "rambler register v$ramblerReg overwritten at instruction $i before $targetIndex in $methodName"
        }
    }
    for (i in (standardCastIndex + 1)..targetIndex) {
        check(!instructions[i].overwritesRegister(standardReg)) {
            "standard register v$standardReg overwritten at instruction $i before $targetIndex in $methodName"
        }
    }
}

private fun Instruction.overwritesRegister(target: Int): Boolean {
    val oneReg = this as? OneRegisterInstruction ?: return false
    if (opcode.setsWideRegister()) {
        return oneReg.registerA == target || oneReg.registerA + 1 == target
    }
    return opcode.setsRegister() && oneReg.registerA == target
}

private fun BytecodePatchContext.hookRamblerSelectionGates(info: OfficialPrefInfo) {
    val suppressCall = RuntimeCallId.GIGAAM_DICTATION_SHOULD_SUPPRESS_RAMBLER
    val suppressRef = RuntimeAbiCatalog.abi(suppressCall).reference
    val targets = mutableListOf<MethodKey>()
    classDefForEach { classDef ->
        val type = classDef.type
        if (type == VOICE_SETTINGS_FRAGMENT || type.startsWith("Lcom/akshaykadam/pixelboard/")) {
            return@classDefForEach
        }
        for (method in classDef.methods) {
            if (!AccessFlags.STATIC.isSet(method.accessFlags)) continue
            if (method.returnType != "Z") continue
            if (method.parameterTypes.map { it.toString() } != listOf(ANDROID_CONTEXT)) continue
            val instructions = method.implementation?.instructions ?: continue
            val hasResId = instructions.any { inst ->
                (inst as? NarrowLiteralInstruction)?.narrowLiteral == info.enableJetsonResId
            }
            if (!hasResId) continue
            val readsPrefBool = instructions.any { inst ->
                if (!inst.isOpcode("INVOKE_VIRTUAL") && !inst.isOpcode("INVOKE_VIRTUAL_RANGE")) {
                    return@any false
                }
                val ref = (inst as? ReferenceInstruction)?.reference as? MethodReference
                    ?: return@any false
                ref.definingClass == info.prefStoreClass &&
                    ref.parameterTypes.map { it.toString() } == listOf("I", "Z") &&
                    ref.returnType == "Z"
            }
            if (!readsPrefBool) continue
            targets.add(
                MethodKey(
                    definingClass = type,
                    name = method.name,
                    parameterTypes = method.parameterTypes.map { it.toString() },
                    returnType = method.returnType,
                ),
            )
        }
    }

    for (target in targets) {
        val mutableClass = mutableClassDefByOrNull(target.definingClass) ?: continue
        val method = mutableClass.methods.firstOrNull {
            it.name == target.name &&
                it.returnType == target.returnType &&
                it.parameterTypes.map { p -> p.toString() } == target.parameterTypes
        } ?: continue
        val implementation = method.implementation ?: continue
        val instructions = implementation.instructions
        if (instructions.any { it.isMethodReference(suppressRef) }) continue
        if (implementation.registerCount < 2) continue
        method.addInstructionsWithLabels(
            0,
            """
                ${RuntimeCallEmitter.invoke(suppressCall, "p0 .. p0")}
                move-result v0
                if-eqz v0, :gigaam_allow_rambler
                const/4 v0, 0x0
                return v0
            """.trimIndent(),
            ExternalLabel("gigaam_allow_rambler", instructions.first()),
        )
    }
}

private fun MutableMethod.containsString(value: String): Boolean =
    implementation?.instructions?.any { inst ->
        ((inst as? ReferenceInstruction)?.reference as? StringReference)?.string == value
    } == true

private fun formatInvoke(baseOpcode: String, registers: List<Int>, reference: String): String {
    val fits35c = registers.size <= 5 && registers.all { it <= 15 }
    return if (fits35c) {
        "$baseOpcode {${registers.joinToString(", ") { "v$it" }}}, $reference"
    } else {
        require(registers.isNotEmpty() && registers.zipWithNext().all { (a, b) -> b == a + 1 }) {
            "Registers $registers cannot be encoded as $baseOpcode/range for $reference"
        }
        "$baseOpcode/range {v${registers.first()} .. v${registers.last()}}, $reference"
    }
}
