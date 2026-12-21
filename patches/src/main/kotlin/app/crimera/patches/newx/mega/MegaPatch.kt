package app.crimera.patches.newx.mega

import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.misc.extension.newXInitHook
import app.crimera.patches.newx.misc.featureflags.featureFlagPatch
import app.crimera.patches.newx.misc.inlineactions.customizeNewXInlineActionsPatch
import app.crimera.patches.newx.misc.postoptions.COPY_TEXT_ACTION
import app.crimera.patches.newx.misc.postoptions.newXPostOption
import app.crimera.patches.newx.models.newXTimelineModelResolutionPatch
import app.crimera.patches.newx.models.patchBridge
import app.crimera.patches.newx.models.requireBridge
import app.crimera.patches.newx.models.resolvedNewXTimelineModels
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.action
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.settings.toggle
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.p0Register
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element

/**
 * RE feature pack A-AD (2026-12-18 reports). Every feature has its own
 * Advanced Piko toggle; privacy features default ON, risky ones OFF.
 * Manifest parts (queries strip Q, permission diet/payments AD, icon
 * aliases AB) apply at patch time when this patch is selected, because a
 * runtime toggle cannot undo a manifest. Server-gated features (X Money,
 * Premium, calling booking, Grok quota, age/region gates) are not opened.
 */
private const val MEGA_PACKAGE = "Lapp/morphe/extension/newx/mega/"
private const val MEGA_FEATURES = "${MEGA_PACKAGE}MegaFeatures;"
private const val MEGA_PRIVACY = "${MEGA_PACKAGE}MegaPrivacy;"
private const val MEGA_COPY_TEXT_HANDLER = "${MEGA_PACKAGE}MegaCopyTextHandler;"

private data class MegaToggle(val suffix: String, val default: Boolean, val reboot: Boolean = true)

private val MEGA_TOGGLES = listOf(
    MegaToggle("mega_swiss_privacy", true, reboot = false),
    MegaToggle("mega_webview_swiss", true, reboot = false),
    MegaToggle("mega_group_media_harvest", false, reboot = false),
    MegaToggle("mega_anti_tracking", true, reboot = false),
    MegaToggle("mega_relay_killswitch", false, reboot = false),
    MegaToggle("mega_split_tunnel_media_direct", false, reboot = false),
    MegaToggle("mega_hide_seen", false),
    MegaToggle("mega_pip_audio_only", false),
    MegaToggle("mega_debug_menu", false),
    MegaToggle("mega_grok_auto_translate", false),
    MegaToggle("mega_video_quality_4k", false),
    MegaToggle("mega_copy_text", true, reboot = false),
    MegaToggle("mega_hide_metrics", false, reboot = false),
    MegaToggle("mega_dm_ghost", false),
    MegaToggle("mega_undo_delay", false, reboot = false),
    MegaToggle("mega_spaces_extras", false),
    MegaToggle("mega_xchat_extras", false),
    MegaToggle("mega_flag_presets", false),
    MegaToggle("mega_cosmetics_games_ocr", false),
    MegaToggle("mega_bulk_download_export", false, reboot = false),
    MegaToggle("mega_media_vault_exif", false, reboot = false),
    MegaToggle("mega_offline_text_only", false, reboot = false),
    MegaToggle("mega_scheduler_splitter", false, reboot = false),
    MegaToggle("mega_regex_filter", false, reboot = false),
    MegaToggle("mega_visibility_analytics", false, reboot = false),
    MegaToggle("mega_local_backup", false, reboot = false),
    MegaToggle("mega_permission_diet", false),
    MegaToggle("mega_grok_imagine", false),
    MegaToggle("mega_big_picture_notifications", false),
    MegaToggle("mega_sports_hubs", false),
    MegaToggle("mega_multi_account_vault", false, reboot = false),
)

// X 12.53 scan (2026-12-21): flag names verified present in the 12.53 dex
// and not used anywhere in piko before. All default OFF + reboot, because
// flag presets are only registered at Application.onCreate. Orders start
// after the 731-734 entry-point actions, so they cannot reuse 700+index.
private val MEGA_1253_TOGGLES = listOf(
    MegaToggle("mega1253_video_resume_speed", false),
    MegaToggle("mega1253_alt_text_compose", false),
    MegaToggle("mega1253_native_scheduling", false),
    MegaToggle("mega1253_immersive_playlist", false),
    MegaToggle("mega1253_search_type_filter", false),
    MegaToggle("mega1253_home_widgets", false),
)

private object MegaOkHttpBuilderBuildFingerprint : Fingerprint(
    definingClass = "Lokhttp3/OkHttpClient\$Builder;",
    name = "build",
    returnType = "Lokhttp3/OkHttpClient;",
    parameters = emptyList(),
)

private class WebViewRedirect(
    val definingClass: String,
    val name: String,
    val parameters: List<String>,
    val staticSignature: String,
)

private val WEBVIEW_REDIRECTS = listOf(
    WebViewRedirect(
        "Landroid/webkit/WebView;", "loadUrl", listOf("Ljava/lang/String;"),
        "loadUrl(Landroid/webkit/WebView;Ljava/lang/String;)V",
    ),
    WebViewRedirect(
        "Landroid/webkit/WebView;", "loadUrl",
        listOf("Ljava/lang/String;", "Ljava/util/Map;"),
        "loadUrl(Landroid/webkit/WebView;Ljava/lang/String;Ljava/util/Map;)V",
    ),
    WebViewRedirect(
        "Landroid/webkit/WebSettings;", "setUserAgentString", listOf("Ljava/lang/String;"),
        "setUserAgentString(Landroid/webkit/WebSettings;Ljava/lang/String;)V",
    ),
)

private val DIET_PERMISSIONS = setOf(
    "android.permission.READ_CONTACTS",
    "android.permission.READ_CALENDAR",
    "android.permission.WRITE_CALENDAR",
    "android.permission.READ_PHONE_STATE",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.DETECT_SCREEN_CAPTURE",
)

private val PAYMENTS_COMPONENT_PREFIXES = listOf(
    "com.stripe.", "com.plaid.", "com.withpersona.", "com.socure.",
    "com.verygoodsecurity.", "com.pinwheel.", "com.x.payments.",
)

@Suppress("unused")
val megaFeaturePackPatch = patch(
    name = "NewX: RE feature pack A-AD",
    description = "All client-feasible features from the 2026-12-18 X reverse-engineering reports, " +
        "each with its own Advanced toggle: Swiss privacy total, Swiss WebView cage, group chat " +
        "media harvest, anti-tracking, relay kill-switch, hide seen, PiP/audio-only, debug menu, " +
        "Grok translate/Imagine presets, video quality, copy post text, hide metrics, DM ghost, " +
        "Spaces/XChat extras, flag " +
        "presets, bulk download, media vault, text-only saver, scheduler, regex filter, local " +
        "analytics, encrypted backup, permission diet, sports hubs and multi-account vault. " +
        "Server-gated features are not opened. Manifest parts apply at patch time.",
    default = false,
) {
    unsupportedOnMount(default = false)
    compatibleWith(COMPATIBILITY_NEW_X)
    category("NewX patches")
    // customizeNewXInlineActionsPatch installs the InlineActionFilter hook
    // that Mega I (hide metrics) rides on, so I works even if the user
    // deselected that patch on its own (same pattern as Inline download).
    dependsOn(
        newXExtensionPatch,
        featureFlagPatch,
        newXTimelineModelResolutionPatch,
        customizeNewXInlineActionsPatch,
    )

    newXSettings {
        category(Categories.ADVANCED) {
            MEGA_TOGGLES.forEachIndexed { index, mega ->
                toggle(
                    id = "newx.advanced.${mega.suffix}",
                    strings = settingStrings("piko_newx_${mega.suffix}"),
                    order = 700 + index,
                    defaultValue = mega.default,
                    rebootApp = mega.reboot,
                )
            }
            // Entry points for captured group-chat / bulk media, directly
            // after the mega toggles. Without these the harvest store had
            // no UI caller at all.
            action(
                id = "newx.advanced.mega_download_all_captured_media",
                strings = settingStrings("piko_newx_mega_download_all_captured_media"),
                order = 731,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaMediaActions\$DownloadAllCapturedAction;",
            )
            action(
                id = "newx.advanced.mega_export_captured_manifest",
                strings = settingStrings("piko_newx_mega_export_captured_manifest"),
                order = 732,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaMediaActions\$ExportManifestAction;",
            )
            // Report entry points that previously had no UI caller.
            action(
                id = "newx.advanced.mega_show_relay_leak_log",
                strings = settingStrings("piko_newx_mega_show_relay_leak_log"),
                order = 733,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaReportActions\$LeakReportAction;",
            )
            action(
                id = "newx.advanced.mega_show_visibility_report",
                strings = settingStrings("piko_newx_mega_show_visibility_report"),
                order = 734,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaReportActions\$VisibilityReportAction;",
            )
            // Additional Mega entry points (orders 741-749) wiring previously
            // uncalled helpers in MegaPrivacy, MegaMedia, and MegaLocal.
            action(
                id = "newx.advanced.mega_clear_relay_leak_log",
                strings = settingStrings("piko_newx_mega_clear_relay_leak_log"),
                order = 741,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$ClearLeakLogAction;",
            )
            action(
                id = "newx.advanced.mega_sealed_manifest_export",
                strings = settingStrings("piko_newx_mega_sealed_manifest_export"),
                order = 742,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$SealedManifestAction;",
            )
            action(
                id = "newx.advanced.mega_vault_list",
                strings = settingStrings("piko_newx_mega_vault_list"),
                order = 743,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$VaultListAction;",
            )
            action(
                id = "newx.advanced.mega_thread_splitter",
                strings = settingStrings("piko_newx_mega_thread_splitter"),
                order = 744,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$ThreadSplitterAction;",
            )
            action(
                id = "newx.advanced.mega_regex_filter_manage",
                strings = settingStrings("piko_newx_mega_regex_filter_manage"),
                order = 745,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$RegexFilterManageAction;",
            )
            action(
                id = "newx.advanced.mega_local_backup_export",
                strings = settingStrings("piko_newx_mega_local_backup_export"),
                order = 746,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$BackupExportAction;",
            )
            action(
                id = "newx.advanced.mega_local_backup_import",
                strings = settingStrings("piko_newx_mega_local_backup_import"),
                order = 747,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$BackupImportAction;",
            )
            action(
                id = "newx.advanced.mega_multi_account_vault_manage",
                strings = settingStrings("piko_newx_mega_multi_account_vault_manage"),
                order = 748,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$AccountVaultManageAction;",
            )
            // E undo delay: last-resort cancel for a post currently held
            // by the interceptor (primary surfaces are the in-app dialog
            // and the notification action shown while it is held).
            action(
                id = "newx.advanced.mega_cancel_pending_post",
                strings = settingStrings("piko_newx_mega_cancel_pending_post"),
                order = 749,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaLocalActions\$CancelPendingPostAction;",
            )
            // X 12.53 flag presets, after the 731-734 entry actions.
            MEGA_1253_TOGGLES.forEachIndexed { index, mega ->
                toggle(
                    id = "newx.advanced.${mega.suffix}",
                    strings = settingStrings("piko_newx_${mega.suffix}"),
                    order = 735 + index,
                    defaultValue = mega.default,
                    rebootApp = mega.reboot,
                )
            }
        }
    }

    // H: "Copy post text" post-menu option (toggle mega_copy_text gates its
    // appearance in the handler). Carrier/icon verified against X 12.53:
    // FosnrAppealWarning exists in PostActionType and is otherwise unused,
    // ic_vector_copy_stroke exists in resources.arsc. Order after the
    // existing contributions (Translate 250, Browse 260, Filtered 270,
    // Crash 280).
    newXPostOption(
        handlerDescriptor = MEGA_COPY_TEXT_HANDLER,
        actionName = COPY_TEXT_ACTION,
        iconResourceName = "ic_vector_copy_stroke",
        order = 290,
    )

    execute {
        // H bridge: typed read of the timeline post's text getter, same
        // model resolution as the Translator readPostText bridge. The cast
        // throws for a non-post timeline item; the handler treats that as
        // "no post".
        val timelineModels = resolvedNewXTimelineModels()
        val copyTextHandlerClass = mutableClassDefBy(MEGA_COPY_TEXT_HANDLER)
        val readPostText = copyTextHandlerClass.requireBridge(
            "readPostText", "Ljava/lang/Object;", "Ljava/lang/String;",
        )
        readPostText.patchBridge {
            val post = readPostText.p0Register
            checkCast(post, timelineModels.postDescriptor)
            invokeVirtual(timelineModels.postTextGetter, post)
            moveResult(post, "Ljava/lang/String;")
            returnObject(post)
        }

        // Flag presets + privacy/local init at Application.onCreate.
        newXInitHook.fingerprint.method.insertHook(
            index = 0,
            relocateBranchTargets = false,
        ) {
            invokeStatic(methodReference("$MEGA_FEATURES->init()V"))
        }

        // Mega interceptors on every OkHttp client.
        MegaOkHttpBuilderBuildFingerprint.method.addInstructions(
            0,
            "invoke-static { p0 }, $MEGA_FEATURES->configureOkHttpBuilder(Lokhttp3/OkHttpClient\$Builder;)V",
        )

        // R: redirect WebView loadUrl / UA setter to the Swiss cage.
        var webViewReplaced = 0
        classDefForEach { classDef ->
            if (classDef.type.startsWith(MEGA_PACKAGE)) return@classDefForEach
            fun redirectOf(instruction: Instruction): WebViewRedirect? {
                if (instruction.opcode !in setOf(
                        Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_VIRTUAL_RANGE,
                    )
                ) return null
                val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                    ?: return null
                return WEBVIEW_REDIRECTS.firstOrNull {
                    it.definingClass == reference.definingClass &&
                        it.name == reference.name &&
                        it.parameters == reference.parameterTypes.map { type -> type.toString() }
                }
            }
            val hasMatch = classDef.methods.any { method ->
                method.implementation?.instructions?.any { redirectOf(it) != null } == true
            }
            if (!hasMatch) return@classDefForEach
            for (method in mutableClassDefBy(classDef).methods) {
                val instructions = method.implementation?.instructions?.toList() ?: continue
                for ((index, instruction) in instructions.withIndex()) {
                    val redirect = redirectOf(instruction) ?: continue
                    val target = "$MEGA_PRIVACY->${redirect.staticSignature}"
                    val replacement = when (instruction) {
                        is FiveRegisterInstruction -> {
                            val registers = listOf(
                                instruction.registerC, instruction.registerD,
                                instruction.registerE, instruction.registerF,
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
                    webViewReplaced++
                }
            }
        }
        println("Mega pack: WebView calls redirected=$webViewReplaced")

        // Manifest: Q strip <queries>, AD permission diet + payments/KYC
        // components + Sentry PII off, AB enable icon aliases/Grok voice.
        var queriesRemoved = 0
        var permissionsRemoved = 0
        var componentsDisabled = 0
        var aliasesEnabled = 0
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement

            val queries = manifest.getElementsByTagName("queries")
            for (i in queries.length - 1 downTo 0) {
                val element = queries.item(i) as Element
                element.parentNode.removeChild(element)
                queriesRemoved++
            }

            val usesPermissions = manifest.getElementsByTagName("uses-permission")
            for (i in usesPermissions.length - 1 downTo 0) {
                val element = usesPermissions.item(i) as Element
                if (element.getAttribute("android:name") in DIET_PERMISSIONS) {
                    element.parentNode.removeChild(element)
                    permissionsRemoved++
                }
            }

            for (tag in listOf("activity", "activity-alias", "service", "receiver", "provider")) {
                val elements = manifest.getElementsByTagName(tag)
                for (i in elements.length - 1 downTo 0) {
                    val element = elements.item(i) as Element
                    val name = element.getAttribute("android:name")
                    when {
                        PAYMENTS_COMPONENT_PREFIXES.any { name.startsWith(it) } -> {
                            element.setAttribute("android:enabled", "false")
                            componentsDisabled++
                        }
                        name.startsWith("com.x.appicon.icon") ||
                            name.contains("grok", ignoreCase = true) &&
                            (name.contains("voice", ignoreCase = true) ||
                                name.contains("assistant", ignoreCase = true)) -> {
                            if (element.getAttribute("android:enabled") == "false") {
                                element.setAttribute("android:enabled", "true")
                                aliasesEnabled++
                            }
                        }
                    }
                }
            }

            val application = manifest.getElementsByTagName("application").item(0) as? Element
            if (application != null) {
                val metaData = application.getElementsByTagName("meta-data")
                for (i in metaData.length - 1 downTo 0) {
                    val element = metaData.item(i) as Element
                    val name = element.getAttribute("android:name")
                    if (name.contains("sentry", ignoreCase = true) &&
                        name.contains("pii", ignoreCase = true)
                    ) {
                        element.setAttribute("android:value", "false")
                    }
                }
            }
            // E undo delay: notification Batalkan/Kirim-sekarang actions
            // target this receiver (explicit intent, exported=false),
            // following the NewX crash-log receiver pattern.
            val receiverName =
                "app.morphe.extension.newx.mega.MegaUndoCancelReceiver"
            val existingReceivers = manifest.getElementsByTagName("receiver")
            var receiverDeclared = false
            for (i in 0 until existingReceivers.length) {
                val element = existingReceivers.item(i) as Element
                if (element.getAttribute("android:name") == receiverName) {
                    receiverDeclared = true
                    break
                }
            }
            val applicationElement =
                manifest.getElementsByTagName("application").item(0) as? Element
            if (!receiverDeclared && applicationElement != null) {
                val receiver = document.createElement("receiver")
                receiver.setAttribute("android:name", receiverName)
                receiver.setAttribute("android:exported", "false")
                applicationElement.appendChild(receiver)
            }
        }
        println(
            "Mega pack manifest: queriesRemoved=$queriesRemoved " +
                "permissionsRemoved=$permissionsRemoved componentsDisabled=$componentsDisabled " +
                "aliasesEnabled=$aliasesEnabled",
        )
    }
}
