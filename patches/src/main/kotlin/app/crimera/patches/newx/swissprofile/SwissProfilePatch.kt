package app.crimera.patches.newx.swissprofile

import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.misc.extension.newXInitHook
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.settings.toggle
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.returnEarly
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_PACKAGE = "Lapp/morphe/extension/newx/swissprofile/"
private const val EXTENSION_CLASS = "${EXTENSION_PACKAGE}SwissProfile;"

private object OkHttpBuilderBuildFingerprint : Fingerprint(
    definingClass = "Lokhttp3/OkHttpClient\$Builder;",
    name = "build",
    returnType = "Lokhttp3/OkHttpClient;",
    parameters = emptyList(),
)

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
        "Landroid/telephony/TelephonyManager;",
        name,
        parameters,
        "$name(Landroid/telephony/TelephonyManager;${parameters.joinToString("")})$returnType",
    )

private fun subscription(name: String, returnType: String = "Ljava/lang/String;") =
    RedirectedCall(
        "Landroid/telephony/SubscriptionInfo;",
        name,
        emptyList(),
        "$name(Landroid/telephony/SubscriptionInfo;)$returnType",
    )

private fun address(name: String) =
    RedirectedCall(
        "Landroid/location/Address;",
        name,
        emptyList(),
        "$name(Landroid/location/Address;)Ljava/lang/String;",
    )

private val REDIRECTED_INVOKE_OPCODES = setOf(
    Opcode.INVOKE_VIRTUAL,
    Opcode.INVOKE_VIRTUAL_RANGE,
    Opcode.INVOKE_STATIC,
    Opcode.INVOKE_STATIC_RANGE,
)

private val REDIRECTED_CALLS = listOf(
    // TelephonyManager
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
    telephony("getSimCarrierId", returnType = "I"),
    telephony("getSimSpecificCarrierId", returnType = "I"),
    telephony("getSimCarrierIdName", returnType = "Ljava/lang/CharSequence;"),
    telephony("getSimSpecificCarrierIdName", returnType = "Ljava/lang/CharSequence;"),
    telephony("isDataRoamingEnabled", returnType = "Z"),
    // SubscriptionInfo
    subscription("getCountryIso"),
    subscription("getCarrierName", "Ljava/lang/CharSequence;"),
    subscription("getDisplayName", "Ljava/lang/CharSequence;"),
    subscription("getNumber"),
    subscription("getMccString"),
    subscription("getMncString"),
    subscription("getCarrierId", "I"),
    subscription("getIccId"),
    subscription("getDataRoaming", "I"),
    // Locale / ICU / LocaleList / Configuration
    RedirectedCall(
        "Ljava/util/Locale;",
        "getDefault",
        emptyList(),
        "localeDefault()Ljava/util/Locale;",
    ),
    RedirectedCall(
        "Ljava/util/Locale;",
        "getDefault",
        listOf("Ljava/util/Locale\$Category;"),
        "localeDefault(Ljava/util/Locale\$Category;)Ljava/util/Locale;",
    ),
    RedirectedCall(
        "Landroid/icu/util/ULocale;",
        "getDefault",
        emptyList(),
        "uLocaleDefault()Landroid/icu/util/ULocale;",
    ),
    RedirectedCall(
        "Landroid/os/LocaleList;",
        "getDefault",
        emptyList(),
        "localeListDefault()Landroid/os/LocaleList;",
    ),
    RedirectedCall(
        "Landroid/os/LocaleList;",
        "getAdjustedDefault",
        emptyList(),
        "localeListDefault()Landroid/os/LocaleList;",
    ),
    RedirectedCall(
        "Landroid/content/res/Configuration;",
        "getLocales",
        emptyList(),
        "getLocales(Landroid/content/res/Configuration;)Landroid/os/LocaleList;",
    ),
    // TimeZone / ZoneId / ICU TimeZone / Calendar
    RedirectedCall(
        "Ljava/util/TimeZone;",
        "getDefault",
        emptyList(),
        "timeZoneDefault()Ljava/util/TimeZone;",
    ),
    RedirectedCall(
        "Ljava/time/ZoneId;",
        "systemDefault",
        emptyList(),
        "zoneIdDefault()Ljava/time/ZoneId;",
    ),
    RedirectedCall(
        "Landroid/icu/util/TimeZone;",
        "getDefault",
        emptyList(),
        "icuTimeZoneDefault()Landroid/icu/util/TimeZone;",
    ),
    RedirectedCall(
        "Ljava/util/Calendar;",
        "getInstance",
        emptyList(),
        "calendarInstance()Ljava/util/Calendar;",
    ),
    RedirectedCall(
        "Ljava/util/Calendar;",
        "getInstance",
        listOf("Ljava/util/Locale;"),
        "calendarInstance(Ljava/util/Locale;)Ljava/util/Calendar;",
    ),
    // Location / Address / Wi-Fi
    RedirectedCall(
        "Landroid/location/Location;",
        "getLatitude",
        emptyList(),
        "getLatitude(Landroid/location/Location;)D",
    ),
    RedirectedCall(
        "Landroid/location/Location;",
        "getLongitude",
        emptyList(),
        "getLongitude(Landroid/location/Location;)D",
    ),
    RedirectedCall(
        "Landroid/location/Location;",
        "getAccuracy",
        emptyList(),
        "getAccuracy(Landroid/location/Location;)F",
    ),
    RedirectedCall(
        "Landroid/location/Location;",
        "isFromMockProvider",
        emptyList(),
        "isFromMockProvider(Landroid/location/Location;)Z",
    ),
    RedirectedCall(
        "Landroid/location/Location;",
        "isMock",
        emptyList(),
        "isMock(Landroid/location/Location;)Z",
    ),
    RedirectedCall(
        "Landroid/location/LocationManager;",
        "getLastKnownLocation",
        listOf("Ljava/lang/String;"),
        "getLastKnownLocation(Landroid/location/LocationManager;Ljava/lang/String;)Landroid/location/Location;",
    ),
    address("getCountryCode"),
    address("getCountryName"),
    address("getLocality"),
    address("getAdminArea"),
    address("getPostalCode"),
    RedirectedCall(
        "Landroid/net/wifi/WifiInfo;",
        "getBSSID",
        emptyList(),
        "getBSSID(Landroid/net/wifi/WifiInfo;)Ljava/lang/String;",
    ),
    RedirectedCall(
        "Landroid/net/wifi/WifiInfo;",
        "getSSID",
        emptyList(),
        "getSSID(Landroid/net/wifi/WifiInfo;)Ljava/lang/String;",
    ),
    RedirectedCall(
        "Landroid/net/wifi/WifiManager;",
        "getScanResults",
        emptyList(),
        "getScanResults(Landroid/net/wifi/WifiManager;)Ljava/util/List;",
    ),
)

private fun redirectedCallOf(instruction: Instruction): RedirectedCall? {
    if (instruction.opcode !in REDIRECTED_INVOKE_OPCODES) return null
    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    return REDIRECTED_CALLS.firstOrNull {
        it.definingClass == reference.definingClass &&
            it.name == reference.name &&
            it.parameters == reference.parameterTypes.map { type -> type.toString() }
    }
}

private fun configurationMccMncConstReplacement(instruction: Instruction): Pair<String, String>? {
    if (instruction.opcode != Opcode.IGET) return null
    val twoReg = instruction as? TwoRegisterInstruction ?: return null
    val field = (instruction as? ReferenceInstruction)?.reference as? FieldReference ?: return null
    if (field.definingClass != "Landroid/content/res/Configuration;" || field.type != "I") return null
    return when (field.name) {
        "mcc" -> "Configuration.mcc" to "const/16 v${twoReg.registerA}, 228"
        "mnc" -> "Configuration.mnc" to "const/4 v${twoReg.registerA}, 1"
        else -> null
    }
}

@Suppress("unused")
val swissProfilePatch = patch(
    name = "Swiss profile",
    description = "Makes X see a Swiss device: SIM and network country ch, operator 22801 Swisscom, " +
        "a +41 phone number, de-CH locale, Europe/Zurich timezone, Zurich GPS coordinates, and " +
        "and Advanced Piko settings to relay every X host after login (relay stays off during login), " +
        "through the Worker relay (Worker murni by default, no Proton) so the phone IP never reaches X on OkHttp paths.",
    default = false,
) {
    unsupportedOnMount(default = false)
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    newXSettings {
        category(Categories.ADVANCED) {
            toggle(
                id = "newx.advanced.swiss_relay_all_hosts",
                strings = settingStrings("piko_newx_swiss_relay_all_hosts"),
                order = 650,
                defaultValue = true,
                rebootApp = false,
            )
            // Relay egress mode: OFF = Worker murni (default, no Proton),
            // ON = Worker + Proton Swiss (explicit opt-in only).
            // Setting id bumped to _v2 so a stored ON from older builds
            // cannot keep Proton on after the default flipped.
            toggle(
                id = "newx.advanced.swiss_relay_proton_mode_v2",
                strings = settingStrings("piko_newx_swiss_relay_proton_mode"),
                order = 651,
                defaultValue = false,
                rebootApp = false,
            )
        }
    }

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

        // Lock process-local TimeZone / Locale / LocaleList defaults as early as Application.onCreate().
        newXInitHook.fingerprint.method.insertHook(
            index = 0,
            relocateBranchTargets = false,
        ) {
            invokeStatic(methodReference("$EXTENSION_CLASS->init()V"))
        }

        // Install SwissNetworkInterceptor on every OkHttpClient so the user can switch
        // between Worker murni (default) and Proton CH relay live from Piko Settings.
        OkHttpBuilderBuildFingerprint.method.addInstructions(
            0,
            "invoke-static { p0 }, $EXTENSION_CLASS->configureOkHttpBuilder(Lokhttp3/OkHttpClient\$Builder;)V",
        )

        // Every matching framework call / Configuration.mcc|mnc read in the app is redirected to
        // SwissProfile (matched by framework class/method, never obfuscated).
        var replaced = 0
        val byName = mutableMapOf<String, Int>()

        classDefForEach { classDef ->
            if (classDef.type.startsWith(EXTENSION_PACKAGE)) return@classDefForEach
            val hasMatch = classDef.methods.any { method ->
                method.implementation?.instructions?.any {
                    redirectedCallOf(it) != null || configurationMccMncConstReplacement(it) != null
                } == true
            }
            if (!hasMatch) return@classDefForEach

            for (method in mutableClassDefBy(classDef).methods) {
                val instructions = method.implementation?.instructions?.toList() ?: continue
                for ((index, instruction) in instructions.withIndex()) {
                    val fieldReplacement = configurationMccMncConstReplacement(instruction)
                    if (fieldReplacement != null) {
                        method.replaceInstruction(index, fieldReplacement.second)
                        replaced++
                        byName.merge(fieldReplacement.first, 1, Int::plus)
                        continue
                    }

                    val call = redirectedCallOf(instruction) ?: continue
                    val target = "$EXTENSION_CLASS->${call.staticSignature}"
                    val replacement = when (instruction) {
                        is FiveRegisterInstruction -> {
                            val registers = listOf(
                                instruction.registerC,
                                instruction.registerD,
                                instruction.registerE,
                                instruction.registerF,
                                instruction.registerG,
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
