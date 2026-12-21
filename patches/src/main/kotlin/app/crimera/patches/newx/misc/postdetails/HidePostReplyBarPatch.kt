package app.crimera.patches.newx.misc.postdetails

import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.valueReachesRegister
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.SETTINGS_REGISTRY_DESCRIPTOR
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.numberOfParameterRegisters
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val INLINE_COMPOSER_SLOT_TAG = "inline-composer-slot"
private const val SLOT_NAVIGATION_PREFIX = "Lcom/arkivanov/decompose/router/slot/"
private const val COMPOSER_PACKAGE_PREFIX = "Lcom/x/composer/"
private const val FUNCTION1_DESCRIPTOR = "Lkotlin/jvm/functions/Function1;"
private const val FUNCTION2_DESCRIPTOR = "Lkotlin/jvm/functions/Function2;"

private val inlineComposerSlotFingerprint =
    Fingerprint(
        name = "<init>",
        filters = listOf(string(INLINE_COMPOSER_SLOT_TAG)),
    )

internal data class MediaInlineComposerFactoryGate(
    val ifEqzIndex: Int,
    val factoryRegister: Int,
)

/**
 * 12.53 gate: `if (flag || lazy.value != null) create slot else slot = null`. Jumping from
 * [ifNezIndex] over [skipCount] original instructions lands on the native null-slot path.
 */
internal data class MediaInlineComposerLazyGate(
    val ifNezIndex: Int,
    val skipCount: Int,
)

internal fun resolveMediaInlineComposerFactoryGate(
    ownerType: String,
    instructions: List<Instruction>,
): MediaInlineComposerFactoryGate =
    requireExactlyOne(
        "NewX media inline-composer factory gate",
        mediaInlineComposerFactoryGateCandidates(ownerType, instructions),
    ) { "ifEqzIndex=${it.ifEqzIndex}, reg=v${it.factoryRegister}" }

private fun mediaInlineComposerFactoryGateCandidates(
    ownerType: String,
    instructions: List<Instruction>,
): List<MediaInlineComposerFactoryGate> {
    val offsets = IntArray(instructions.size)
    var runningOffset = 0
    for (index in instructions.indices) {
        offsets[index] = runningOffset
        runningOffset += instructions[index].codeUnits
    }

    val stringIndex =
        requireExactlyOne(
            "Media $INLINE_COMPOSER_SLOT_TAG string",
            instructions.indices.filter { index ->
                val insn = instructions[index]
                (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                    (insn as? ReferenceInstruction)?.reference?.toString() == INLINE_COMPOSER_SLOT_TAG
            },
        ) { "index=$it" }

    val candidates = mutableListOf<MediaInlineComposerFactoryGate>()
    for (ifIdx in 0 until stringIndex) {
        val ifInsn = instructions[ifIdx]
        if (ifInsn.opcode != Opcode.IF_EQZ) continue
        val targetOffset = offsets[ifIdx] + (ifInsn as OffsetInstruction).codeOffset
        if (targetOffset <= offsets[stringIndex]) continue

        val factoryReg = (ifInsn as OneRegisterInstruction).registerA
        val hasProvenFactoryLoad =
            (0 until ifIdx).any { igetIdx ->
                val iget = instructions[igetIdx]
                if (iget.opcode != Opcode.IGET_OBJECT) return@any false
                val field = (iget as? ReferenceInstruction)?.reference as? FieldReference ?: return@any false
                field.definingClass == ownerType &&
                    field.type.startsWith(COMPOSER_PACKAGE_PREFIX) &&
                    instructions.valueReachesRegister(
                        igetIdx,
                        (iget as TwoRegisterInstruction).registerA,
                        ifIdx,
                        factoryReg,
                    )
            }
        if (hasProvenFactoryLoad) {
            candidates += MediaInlineComposerFactoryGate(ifEqzIndex = ifIdx, factoryRegister = factoryReg)
        }
    }

    return candidates.distinct()
}

private const val LAZY_DESCRIPTOR = "Lkotlin/Lazy;"

/**
 * Resolves the 12.53 media gate: a boolean owner field or a non-null owner Lazy value
 * creates the inline-composer slot, otherwise the slot value stays null and control jumps
 * past the slot construction. Both branches target the same creation block, which loads
 * [INLINE_COMPOSER_SLOT_TAG].
 */
internal fun resolveMediaInlineComposerLazyGate(
    ownerType: String,
    instructions: List<Instruction>,
): MediaInlineComposerLazyGate {
    val offsets = IntArray(instructions.size)
    var runningOffset = 0
    for (index in instructions.indices) {
        offsets[index] = runningOffset
        runningOffset += instructions[index].codeUnits
    }
    val indexByOffset = offsets.withIndex().associate { (index, offset) -> offset to index }
    val stringIndex =
        requireExactlyOne(
            "Media $INLINE_COMPOSER_SLOT_TAG string",
            instructions.indices.filter { index ->
                val insn = instructions[index]
                (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                    (insn as? ReferenceInstruction)?.reference?.toString() == INLINE_COMPOSER_SLOT_TAG
            },
        ) { "index=$it" }

    fun provenOwnerFieldLoad(
        opcode: Opcode,
        fieldType: (FieldReference) -> Boolean,
        beforeIndex: Int,
        register: Int,
    ): Boolean =
        (0 until beforeIndex).any { igetIdx ->
            val iget = instructions[igetIdx]
            if (iget.opcode != opcode) return@any false
            val field = (iget as? ReferenceInstruction)?.reference as? FieldReference ?: return@any false
            field.definingClass == ownerType &&
                fieldType(field) &&
                instructions.valueReachesRegister(
                    igetIdx,
                    (iget as TwoRegisterInstruction).registerA,
                    beforeIndex,
                    register,
                )
        }

    val candidates = mutableListOf<MediaInlineComposerLazyGate>()
    for (ifIdx in 0 until stringIndex) {
        val flagBranch = instructions[ifIdx]
        if (flagBranch.opcode != Opcode.IF_NEZ) continue
        val creationOffset = offsets[ifIdx] + (flagBranch as OffsetInstruction).codeOffset
        val creationIndex = indexByOffset[creationOffset] ?: continue
        if (creationIndex !in (ifIdx + 1) until stringIndex) continue
        val flagRegister = (flagBranch as OneRegisterInstruction).registerA
        if (!provenOwnerFieldLoad(Opcode.IGET_BOOLEAN, { it.type == "Z" }, ifIdx, flagRegister)) continue

        val lazyCall = instructions.getOrNull(ifIdx + 1) ?: continue
        if (lazyCall.opcode != Opcode.INVOKE_INTERFACE && lazyCall.opcode != Opcode.INVOKE_INTERFACE_RANGE) {
            continue
        }
        val lazyMethod = (lazyCall as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        if (lazyMethod.definingClass != LAZY_DESCRIPTOR ||
            lazyMethod.name != "getValue" ||
            lazyMethod.parameterTypes.isNotEmpty() ||
            lazyMethod.returnType != "Ljava/lang/Object;"
        ) {
            continue
        }
        val lazyReceiver =
            when (lazyCall) {
                is FiveRegisterInstruction -> lazyCall.registerC
                is RegisterRangeInstruction -> lazyCall.startRegister
                else -> continue
            }
        if (!provenOwnerFieldLoad(Opcode.IGET_OBJECT, { it.type == LAZY_DESCRIPTOR }, ifIdx, lazyReceiver)) {
            continue
        }
        val lazyResult = instructions.getOrNull(ifIdx + 2) ?: continue
        if (lazyResult.opcode != Opcode.MOVE_RESULT_OBJECT) continue
        val lazyResultRegister = (lazyResult as OneRegisterInstruction).registerA
        val lazyBranch = instructions.getOrNull(ifIdx + 3) ?: continue
        if (lazyBranch.opcode != Opcode.IF_NEZ ||
            (lazyBranch as OneRegisterInstruction).registerA != lazyResultRegister ||
            offsets[ifIdx + 3] + (lazyBranch as OffsetInstruction).codeOffset != creationOffset
        ) {
            continue
        }
        // Native null path: stage `this`, zero the slot value, jump past construction.
        val nullPathIndices = (ifIdx + 4..ifIdx + 6).filter { it in instructions.indices }
        if (nullPathIndices.size != 3) continue
        val zeroesSlot =
            nullPathIndices.any { index ->
                val insn = instructions[index]
                insn.opcode == Opcode.CONST_4 &&
                    (insn as? NarrowLiteralInstruction)?.narrowLiteral == 0
            }
        val jumpsPastSlot =
            nullPathIndices.any { index ->
                val insn = instructions[index]
                insn.opcode in setOf(Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32) &&
                    offsets[index] + (insn as OffsetInstruction).codeOffset > offsets[stringIndex]
            }
        if (zeroesSlot && jumpsPastSlot) {
            candidates += MediaInlineComposerLazyGate(ifNezIndex = ifIdx, skipCount = 4)
        }
    }
    return requireExactlyOne("NewX media inline-composer lazy gate", candidates.distinct()) {
        "ifNezIndex=${it.ifNezIndex}, skipCount=${it.skipCount}"
    }
}

private fun staticCallArgumentRegisters(instruction: Instruction, parameterTypes: List<CharSequence>): List<Int>? =
    when (instruction) {
        is FiveRegisterInstruction -> {
            val regs =
                listOf(
                    instruction.registerC,
                    instruction.registerD,
                    instruction.registerE,
                    instruction.registerF,
                    instruction.registerG,
                )
            val result = mutableListOf<Int>()
            var pos = 0
            for (type in parameterTypes) {
                if (pos >= instruction.registerCount || pos >= regs.size) return null
                result += regs[pos]
                pos += if (type.toString() == "J" || type.toString() == "D") 2 else 1
            }
            result
        }
        is RegisterRangeInstruction -> {
            val result = mutableListOf<Int>()
            var reg = instruction.startRegister
            val end = instruction.startRegister + instruction.registerCount
            for (type in parameterTypes) {
                val width = if (type.toString() == "J" || type.toString() == "D") 2 else 1
                if (reg + width > end) return null
                result += reg
                reg += width
            }
            result
        }
        else -> null
    }

private fun resolvePostDetailSlotNavigationField(postDetailInit: Match): FieldReference {
    val instructions = postDetailInit.method.instructions.toList()
    val stringIndex =
        requireExactlyOne(
            "PostDetail $INLINE_COMPOSER_SLOT_TAG string",
            instructions.indices.filter { index ->
                val insn = instructions[index]
                (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                    (insn as? ReferenceInstruction)?.reference?.toString() == INLINE_COMPOSER_SLOT_TAG
            },
        ) { "index=$it" }
    val stringReg = (instructions[stringIndex] as OneRegisterInstruction).registerA

    val slotNavTypes = mutableListOf<String>()
    for (callIndex in (stringIndex + 1) until instructions.size) {
        val insn = instructions[callIndex]
        if (insn.opcode != Opcode.INVOKE_STATIC && insn.opcode != Opcode.INVOKE_STATIC_RANGE) continue
        val method = (insn as? ReferenceInstruction)?.reference as? MethodReference ?: continue
        val paramTypes = method.parameterTypes
        val slotTypes = paramTypes.map { it.toString() }.filter { it.startsWith(SLOT_NAVIGATION_PREFIX) }
        if (slotTypes.isEmpty()) continue
        val slotType = requireExactlyOne("PostDetail inline-composer SlotNavigation parameter", slotTypes)
        val argRegs = staticCallArgumentRegisters(insn, paramTypes) ?: continue
        val stringArgMatched =
            paramTypes.indices.any { paramIndex ->
                paramTypes[paramIndex].toString() == "Ljava/lang/String;" &&
                    instructions.valueReachesRegister(stringIndex, stringReg, callIndex, argRegs[paramIndex])
            }
        if (stringArgMatched) {
            slotNavTypes += slotType
        }
    }

    val slotNavType = requireExactlyOne("NewX PostDetail inline-composer SlotNavigation type", slotNavTypes.distinct())
    return requireExactlyOne(
        "NewX PostDetail inline-composer SlotNavigation field",
        postDetailInit.classDef.instanceFields.filter { it.type == slotNavType },
    ) { "${it.definingClass}->${it.name}:${it.type}" }
}

private fun resolvePostDetailSlotActivationCallIndex(
    method: Method,
    slotNavField: FieldReference,
): Int {
    val instructions =
        method.implementation?.instructions?.toList()
            ?: throw PatchException("Method has no implementation: ${method.definingClass}->${method.name}")
    // Decompose's SlotNavigation activation takes a Function1 and a Function2; 12.51
    // swaps their order to (Function2, Function1), so match the pair in either order.
    val expectedParams = setOf(FUNCTION1_DESCRIPTOR, FUNCTION2_DESCRIPTOR)
    val candidates = mutableListOf<Int>()

    for (igetIndex in instructions.indices) {
        val iget = instructions[igetIndex]
        if (iget.opcode != Opcode.IGET_OBJECT) continue
        val field = (iget as? ReferenceInstruction)?.reference as? FieldReference ?: continue
        if (field != slotNavField) continue

        val slotReg = (iget as TwoRegisterInstruction).registerA
        for (callIndex in (igetIndex + 1) until instructions.size) {
            val call = instructions[callIndex]
            val isVirtualOrInterface =
                call.opcode == Opcode.INVOKE_VIRTUAL ||
                    call.opcode == Opcode.INVOKE_VIRTUAL_RANGE ||
                    call.opcode == Opcode.INVOKE_INTERFACE ||
                    call.opcode == Opcode.INVOKE_INTERFACE_RANGE
            if (!isVirtualOrInterface) continue

            val method = (call as? ReferenceInstruction)?.reference as? MethodReference ?: continue
            if (method.definingClass != slotNavField.type) continue
            if (method.returnType != "V") continue
            val parameterTypes = method.parameterTypes.map { it.toString() }
            if (parameterTypes.size != expectedParams.size ||
                parameterTypes.toSet() != expectedParams
            ) {
                continue
            }

            val receiverReg =
                when (call) {
                    is FiveRegisterInstruction -> call.registerC
                    is RegisterRangeInstruction -> call.startRegister
                    else -> continue
                }
            if (instructions.valueReachesRegister(igetIndex, slotReg, callIndex, receiverReg)) {
                candidates += callIndex
            }
        }
    }

    return requireExactlyOne("NewX PostDetail SlotNavigation activation call", candidates.distinct()) {
        "index=$it in ${method.definingClass}->${method.name}"
    }
}

private fun MutableClass.expandWithReservedByteRegister(original: MutableMethod): Pair<MutableMethod, Int> {
    val originalRegisterCount =
        original.implementation?.registerCount
            ?: throw PatchException("Method has no implementation: ${original.definingClass}->${original.name}")
    if (originalRegisterCount > 255) {
        throw PatchException(
            "Reserved setting register v$originalRegisterCount exceeds 8-bit limit in " +
                "${original.definingClass}->${original.name}",
        )
    }
    val expanded = original.cloneMutable(additionalRegisters = original.numberOfParameterRegisters + 1)
    methods.remove(original)
    methods.add(expanded)
    return expanded to originalRegisterCount
}

@Suppress("unused")
val newXHidePostReplyBarPatch =
    patch(
        name = "NewX: Hide post reply bar",
        description = "Hides the persistent post-detail reply bar while keeping the compose button available.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val hidePostReplyBar =
            newXToggle(
                id = "newx.post_actions_media.hide_post_reply_bar",
                category = Categories.POST_ACTIONS_MEDIA,
                strings = settingStrings("piko_newx_hide_post_reply_bar"),
                order = 100,
                defaultValue = false,
            )

        execute {
            val slotMatches = inlineComposerSlotFingerprint.matchAllOrNull().orEmpty()
            if (slotMatches.size != 2) {
                throw PatchException(
                    "Expected exactly 2 constructors defining '$INLINE_COMPOSER_SLOT_TAG', found ${slotMatches.size}: " +
                        slotMatches.joinToString { "${it.classDef.type}->${it.method.name}" },
                )
            }

            // Part A: PostDetail activates its inline-composer SlotNavigation in an async coroutine;
            // skipping that activation leaves the child slot empty so post detail and sheet hosts omit
            // the inline composer natively.
            val postDetailInit =
                requireExactlyOne(
                    "NewX PostDetail inline-composer-slot constructor",
                    slotMatches.filter { it.classDef.type.startsWith("Lcom/x/postdetail/") },
                ) { it.classDef.type }
            val slotNavField = resolvePostDetailSlotNavigationField(postDetailInit)
            val activationReaders =
                Fingerprint(
                    filters =
                        listOf(
                            fieldAccess(
                                opcode = Opcode.IGET_OBJECT,
                                definingClass = slotNavField.definingClass,
                                name = slotNavField.name,
                                type = slotNavField.type,
                            ),
                        ),
                ).matchAllOrNull().orEmpty()
            val activationMatch =
                requireExactlyOne("NewX PostDetail inline-composer activation method", activationReaders) {
                    "${it.classDef.type}->${it.method.name}"
                }
            val activationOwner = mutableClassDefBy(activationMatch.classDef.type)
            val (expandedActivationMethod, activationSettingRegister) =
                activationOwner.expandWithReservedByteRegister(activationMatch.method)
            val activationCallIndex = resolvePostDetailSlotActivationCallIndex(expandedActivationMethod, slotNavField)
            expandedActivationMethod.insertHook(index = activationCallIndex, relocateBranchTargets = true) {
                constString(activationSettingRegister, hidePostReplyBar.id)
                invokeStatic(
                    methodReference(
                        "$SETTINGS_REGISTRY_DESCRIPTOR->getBooleanOrDefault(Ljava/lang/String;)Z",
                    ),
                    activationSettingRegister,
                )
                moveResult(activationSettingRegister, "Z")
                ifNez(activationSettingRegister, Target.AfterOriginal(1))
            }

            // Part B: Media viewer checks whether its minimal-composer factory field is non-null before
            // constructing "inline-composer-slot"; zeroing that local right before if-eqz skips slot
            // initialization while preserving Media navigationBars gesture padding. 12.53 gates on
            // `flag || lazy.value != null` instead; jumping to its native null-slot path has the
            // same effect.
            val mediaInit =
                requireExactlyOne(
                    "NewX Media inline-composer-slot constructor",
                    slotMatches.filter { it.classDef.type.startsWith("Lcom/x/media/") },
                ) { it.classDef.type }
            val mediaOwner = mutableClassDefBy(mediaInit.classDef.type)
            val (expandedMediaInit, mediaSettingRegister) =
                mediaOwner.expandWithReservedByteRegister(mediaInit.method)
            val mediaInstructions = expandedMediaInit.instructions.toList()
            val factoryGates =
                mediaInlineComposerFactoryGateCandidates(
                    ownerType = mediaInit.classDef.type,
                    instructions = mediaInstructions,
                )
            if (factoryGates.size > 1) {
                throw PatchException(
                    "Expected exactly one NewX media inline-composer factory gate, " +
                        "found ${factoryGates.size}: $factoryGates",
                )
            }
            val factoryGate = factoryGates.singleOrNull()
            if (factoryGate != null) {
                if (factoryGate.factoryRegister !in 0..15) {
                    throw PatchException(
                        "Media inline-composer factory register out of 4-bit range: " +
                            "v${factoryGate.factoryRegister}",
                    )
                }
                expandedMediaInit.insertHook(index = factoryGate.ifEqzIndex, relocateBranchTargets = true) {
                    constString(mediaSettingRegister, hidePostReplyBar.id)
                    invokeStatic(
                        methodReference(
                            "$SETTINGS_REGISTRY_DESCRIPTOR->getBooleanOrDefault(Ljava/lang/String;)Z",
                        ),
                        mediaSettingRegister,
                    )
                    moveResult(mediaSettingRegister, "Z")
                    ifEqz(mediaSettingRegister, Target.Original)
                    constInt(factoryGate.factoryRegister, 0)
                }
            } else {
                val lazyGate =
                    resolveMediaInlineComposerLazyGate(
                        ownerType = mediaInit.classDef.type,
                        instructions = mediaInstructions,
                    )
                expandedMediaInit.insertHook(index = lazyGate.ifNezIndex, relocateBranchTargets = true) {
                    constString(mediaSettingRegister, hidePostReplyBar.id)
                    invokeStatic(
                        methodReference(
                            "$SETTINGS_REGISTRY_DESCRIPTOR->getBooleanOrDefault(Ljava/lang/String;)Z",
                        ),
                        mediaSettingRegister,
                    )
                    moveResult(mediaSettingRegister, "Z")
                    ifNez(mediaSettingRegister, Target.AfterOriginal(lazyGate.skipCount))
                }
            }
        }
    }
