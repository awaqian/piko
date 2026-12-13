package app.crimera.patches.newx.swissprofile

import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.returnEarly
import app.morphe.patcher.Fingerprint
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS = "Lapp/morphe/extension/newx/swissprofile/SwissProfile;"

/**
 * One framework call that is redirected to SwissProfile. [staticSignature] is
 * the extension method: for instance calls the receiver becomes the first
 * argument, so the invoke can be swapped in place with the same registers.
 */
private class RedirectedCall(
    val definingClass: String,
    val name: String,
    val parameters: List<String>,
    val staticSignature: String,
)

private fun telephony(name: String, parameters: List<String> = emptyList(), returnType: String = "Ljava/lang/String;") =
    RedirectedCall(
        "Landroid/telephony/TelephonyManager;", name, parameters,
        "$name(Landroid/telephony/TelephonyManager;${parameters.joinToString("")})$returnType",
    )

private fun subscription(name: String, returnType: String = "Ljava/lang/String;") =
    RedirectedCall(
        "Landroid/telephony/SubscriptionInfo;", name, emptyList(),
        "$name(Landroid/telephony/SubscriptionInfo;)$returnType",
    )

private val REDIRECTED_CALLS = listOf(
    telephony("getSimCountryIso"),
    telephony("getSimCountryIso", listOf("I")),
    telephony("getNetworkCountryIso"),
    telephony("getNetworkCountryIso", listOf("I")),
    telephony("getSimOperator"),
    telephony("getSimOperatorName"),
    telephony("getNetworkOperator"),
    telephony("getNetworkOperatorName"),
    telephony("getLine1Number"),
    telephony("getLine1Number", listOf("I")),
    subscription("getCountryIso"),
    subscription("getCarrierName", "Ljava/lang/CharSequence;"),
    subscription("getDisplayName", "Ljava/lang/CharSequence;"),
    subscription("getNumber"),
    subscription("getMccString"),
    subscription("getMncString"),
    RedirectedCall(
        "Ljava/util/Locale;", "getDefault", emptyList(),
        "localeDefault()Ljava/util/Locale;",
    ),
    RedirectedCall(
        "Ljava/util/Locale;", "getDefault", listOf("Ljava/util/Locale\$Category;"),
        "localeDefault(Ljava/util/Locale\$Category;)Ljava/util/Locale;",
    ),
    RedirectedCall(
        "Ljava/util/TimeZone;", "getDefault", emptyList(),
        "timeZoneDefault()Ljava/util/TimeZone;",
    ),
    RedirectedCall(
        "Landroid/location/Location;", "getLatitude", emptyList(),
        "getLatitude(Landroid/location/Location;)D",
    ),
    RedirectedCall(
        "Landroid/location/Location;", "getLongitude", emptyList(),
        "getLongitude(Landroid/location/Location;)D",
    ),
    RedirectedCall(
        "Landroid/location/Location;", "getAccuracy", emptyList(),
        "getAccuracy(Landroid/location/Location;)F",
    ),
    RedirectedCall(
        "Landroid/location/LocationManager;", "getLastKnownLocation", listOf("Ljava/lang/String;"),
        "getLastKnownLocation(Landroid/location/LocationManager;Ljava/lang/String;)Landroid/location/Location;",
    ),
)

private fun redirectedCallOf(instruction: Any): RedirectedCall? {
    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    return REDIRECTED_CALLS.firstOrNull {
        it.definingClass == reference.definingClass &&
            it.name == reference.name &&
            it.parameters == reference.parameterTypes.map { type -> type.toString() }
    }
}

@Suppress("unused")
val swissProfilePatch = patch(
    name = "Swiss profile",
    description = "Makes X see a Swiss device: SIM and network country ch, operator 22801 Swisscom, " +
        "a +41 phone number, de-CH locale, Europe/Zurich timezone and Zurich GPS coordinates. " +
        "Local signals only; the server still sees your IP, so combine with a Swiss/European relay or VPN.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    val phoneNumber by stringOption(
        key = "phoneNumber",
        default = "+41791234567",
        title = "Swiss phone number",
        description = "Number X reads from the SIM (getLine1Number). This does not change the number registered on your X account.",
    )

    execute {
        Fingerprint(
            definingClass = EXTENSION_CLASS,
            name = "getPhoneNumber",
        ).method.returnEarly(phoneNumber?.trim()?.ifEmpty { "+41791234567" } ?: "+41791234567")

        // Every matching framework call in the whole app is redirected to
        // SwissProfile (matched by framework class/method, never obfuscated),
        // replaced in place by an invoke-static with the same registers.
        var replaced = 0
        val byName = mutableMapOf<String, Int>()

        classDefForEach { classDef ->
            if (classDef.type == EXTENSION_CLASS) return@classDefForEach
            val hasCall = classDef.methods.any { method ->
                method.implementation?.instructions?.any { redirectedCallOf(it) != null } == true
            }
            if (!hasCall) return@classDefForEach

            for (method in mutableClassDefBy(classDef).methods) {
                val instructions = method.implementation?.instructions?.toList() ?: continue
                for ((index, instruction) in instructions.withIndex()) {
                    val call = redirectedCallOf(instruction) ?: continue
                    val target = "$EXTENSION_CLASS->${call.staticSignature}"
                    val replacement = when (instruction) {
                        is FiveRegisterInstruction -> {
                            val registers = listOf(
                                instruction.registerC, instruction.registerD, instruction.registerE,
                                instruction.registerF, instruction.registerG,
                            ).take(instruction.registerCount)
                            "invoke-static { ${registers.joinToString(", ") { "v$it" }} }, $target"
                        }
                        is RegisterRangeInstruction -> {
                            val first = instruction.startRegister
                            val last = first + instruction.registerCount - 1
                            "invoke-static/range { v$first .. v$last }, $target"
                        }
                        else -> continue
                    }
                    method.replaceInstruction(index, replacement)
                    replaced++
                    byName.merge(call.name, 1, Int::plus)
                }
            }
        }

        check(replaced > 0) { "Swiss profile: no framework call found to redirect in this X version" }
        println("Swiss profile: redirected $replaced calls $byName")
    }
}
