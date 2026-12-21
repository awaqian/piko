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
import app.crimera.patches.newx.timeline.newXTimelineFilterPatch
import app.crimera.patches.newx.timeline.postfilter.newXTimelineTextModelAdapterPatch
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
 * The only manifest part left here is the Q <queries> strip, applied at
 * patch time when this patch is selected, because a runtime toggle cannot
 * undo a manifest. AD (permission diet/payments) is its own opt-in patch,
 * "NewX: Permission diet and payments off" (PermissionDietPatch.kt), and AB
 * icon aliases / Grok voice components are switched at runtime from the
 * Advanced actions (orders 750-753), so selecting this pack alone neither
 * diets permissions nor enables every launcher alias. Server-gated
 * features (X Money, Premium, calling booking, Grok quota, age/region
 * gates) are not opened.
 */
private const val MEGA_PACKAGE = "Lapp/morphe/extension/newx/mega/"
private const val MEGA_FEATURES = "${MEGA_PACKAGE}MegaFeatures;"
private const val MEGA_PRIVACY = "${MEGA_PACKAGE}MegaPrivacy;"
private const val MEGA_COPY_TEXT_HANDLER = "${MEGA_PACKAGE}MegaCopyTextHandler;"

// Orders are explicit per toggle (700-730, with 726 retired): the AD
// permission-diet toggle that used to sit at 726 was removed when AD became
// its own patch, and no other toggle may shift because of that removal.
private data class MegaToggle(
    val suffix: String,
    val order: Int,
    val default: Boolean,
    val reboot: Boolean = true,
)

private val MEGA_TOGGLES = listOf(
    MegaToggle("mega_swiss_privacy", 700, true, reboot = false),
    MegaToggle("mega_webview_swiss", 701, true, reboot = false),
    MegaToggle("mega_group_media_harvest", 702, false, reboot = false),
    MegaToggle("mega_anti_tracking", 703, true, reboot = false),
    MegaToggle("mega_relay_killswitch", 704, false, reboot = false),
    MegaToggle("mega_split_tunnel_media_direct", 705, false, reboot = false),
    MegaToggle("mega_hide_seen", 706, false),
    MegaToggle("mega_pip_audio_only", 707, false),
    MegaToggle("mega_debug_menu", 708, false),
    MegaToggle("mega_grok_auto_translate", 709, false),
    MegaToggle("mega_video_quality_4k", 710, false),
    MegaToggle("mega_copy_text", 711, true, reboot = false),
    MegaToggle("mega_hide_metrics", 712, false, reboot = false),
    MegaToggle("mega_dm_ghost", 713, false),
    MegaToggle("mega_undo_delay", 714, false, reboot = false),
    MegaToggle("mega_spaces_extras", 715, false),
    MegaToggle("mega_xchat_extras", 716, false),
    MegaToggle("mega_flag_presets", 717, false),
    // AB gates the 750-753 actions and is read live there; no reboot needed.
    MegaToggle("mega_cosmetics_games_ocr", 718, false, reboot = false),
    MegaToggle("mega_bulk_download_export", 719, false, reboot = false),
    MegaToggle("mega_media_vault_exif", 720, false, reboot = false),
    MegaToggle("mega_offline_text_only", 721, false, reboot = false),
    MegaToggle("mega_scheduler_splitter", 722, false, reboot = false),
    MegaToggle("mega_regex_filter", 723, false, reboot = false),
    MegaToggle("mega_visibility_analytics", 724, false, reboot = false),
    MegaToggle("mega_local_backup", 725, false, reboot = false),
    // 726 retired: was mega_permission_diet (AD), now a separate patch.
    MegaToggle("mega_grok_imagine", 727, false),
    MegaToggle("mega_big_picture_notifications", 728, false),
    MegaToggle("mega_sports_hubs", 729, false),
    MegaToggle("mega_multi_account_vault", 730, false, reboot = false),
)

// X 12.53 scan (2026-12-21): flag names verified present in the 12.53 dex
// and not used anywhere in piko before. All default OFF + reboot, because
// flag presets are only registered at Application.onCreate. Orders start
// after the 731-734 entry-point actions, so they cannot reuse 700+index.
private val MEGA_1253_TOGGLES = listOf(
    MegaToggle("mega1253_video_resume_speed", 735, false),
    MegaToggle("mega1253_alt_text_compose", 736, false),
    MegaToggle("mega1253_native_scheduling", 737, false),
    MegaToggle("mega1253_immersive_playlist", 738, false),
    MegaToggle("mega1253_search_type_filter", 739, false),
    MegaToggle("mega1253_home_widgets", 740, false),
)

// Catalog batch 2026-12-21 (Morphe catalog 289 entries / 206 unique names +
// X 12.53 RE report): flag presets verified in the 12.53 dex by the RE
// report, plus live toggles read per request / per timeline pass. All
// default OFF. Sources/attribution: crimera/piko legacy + dev (GPL-3.0),
// Leoo0x1/morphe-patches telemetry list (GPL-3.0), rikunode hide-modules
// idea (GPL-3.0); implementation is original to this fork, no old-version
// fingerprints ported.
private val MEGA_CATALOG_TOGGLES = listOf(
    MegaToggle("mega_catalog_captions", 754, false),
    MegaToggle("mega_catalog_library", 755, false),
    MegaToggle("mega_catalog_articles_reader", 756, false),
    MegaToggle("mega_catalog_mini_profile", 757, false),
    MegaToggle("mega_catalog_search_sort", 758, false),
    MegaToggle("mega_catalog_lean_lowend", 759, false),
    MegaToggle("mega_catalog_gestures", 760, false),
    MegaToggle("mega_catalog_photo_editor_v2", 761, false),
    MegaToggle("mega_catalog_offline_hub", 762, false),
    MegaToggle("mega_catalog_glass_nav", 763, false),
    MegaToggle("mega_catalog_hide_modules", 764, false),
    MegaToggle("mega_catalog_telemetry_extra", 765, false, reboot = false),
    MegaToggle("mega_catalog_copy_media_link", 766, false, reboot = false),
)

// Batch D (orders 840-853): local timeline-post cache (anti-delete), user
// HTTPS webhook for newly seen posts, auto-archive of registered accounts'
// media, plus cache actions. All default OFF, read live per timeline pass.
// Capture rides NewXTimelineFilter.filterTimelineItems, so the pack depends
// on newXTimelineFilterPatch (hook + id/module bridges) and
// newXTimelineTextModelAdapterPatch (text/author/replied bridges).
private val MEGA_BATCHD_TOGGLES = listOf(
    MegaToggle("mega_batchd_anti_delete", 840, false, reboot = false),
    MegaToggle("mega_batchd_webhook", 841, false, reboot = false),
    MegaToggle("mega_batchd_auto_archive", 842, false, reboot = false),
)
// Batch E candidate features (orders 870-891; 892-899 reserved). All
// default OFF and read live (no reboot): ghost compose, composer
// templates + offline thread queue, timeline dedupe, advanced filter
// (score + expiry mutes; also wires the existing regex filter into the
// timeline), per-source captured-media download, OCR + translate, batch
// face blur + EXIF strip, one-hand floating button, full local backup,
// and local stats. Each toggle gates the action(s) directly below it.
private val MEGA_EXTRA_TOGGLES = listOf(
    MegaToggle("mega_extra_ghost_compose", 870, false, reboot = false),
    MegaToggle("mega_extra_composer_templates", 872, false, reboot = false),
    MegaToggle("mega_extra_timeline_dedupe", 875, false, reboot = false),
    MegaToggle("mega_extra_advanced_filter", 877, false, reboot = false),
    MegaToggle("mega_extra_thread_media_download", 879, false, reboot = false),
    MegaToggle("mega_extra_ocr_translate", 881, false, reboot = false),
    MegaToggle("mega_extra_face_blur_exif", 883, false, reboot = false),
    MegaToggle("mega_extra_one_hand_floating", 885, false, reboot = false),
    MegaToggle("mega_extra_full_backup", 887, false, reboot = false),
    MegaToggle("mega_extra_local_stats", 890, false, reboot = false),
)

private data class MegaExtraAction(
    val suffix: String,
    val order: Int,
    val handler: String,
)

private val MEGA_EXTRA_ACTIONS = listOf(
    MegaExtraAction("mega_extra_ghost_compose_manage", 871, "MegaExtraActions\$GhostComposeAction"),
    MegaExtraAction("mega_extra_composer_templates_manage", 873, "MegaExtraActions\$ComposerTemplatesAction"),
    MegaExtraAction("mega_extra_thread_queue", 874, "MegaExtraActions\$ThreadQueueAction"),
    MegaExtraAction("mega_extra_dedupe_status", 876, "MegaExtraActions\$DedupeStatusAction"),
    MegaExtraAction("mega_extra_advanced_filter_manage", 878, "MegaExtraActions\$AdvancedFilterAction"),
    MegaExtraAction("mega_extra_thread_media_download_manage", 880, "MegaExtraActions\$ThreadMediaDownloadAction"),
    MegaExtraAction("mega_extra_ocr_translate_manage", 882, "MegaExtraMediaActions\$OcrTranslateAction"),
    MegaExtraAction("mega_extra_face_blur_exif_manage", 884, "MegaExtraMediaActions\$FaceBlurExifAction"),
    MegaExtraAction("mega_extra_one_hand_settings", 886, "MegaExtraActions\$OneHandSettingsAction"),
    MegaExtraAction("mega_extra_full_backup_export", 888, "MegaExtraActions\$FullBackupExportAction"),
    MegaExtraAction("mega_extra_full_backup_import", 889, "MegaExtraActions\$FullBackupImportAction"),
    MegaExtraAction("mega_extra_local_stats_manage", 891, "MegaExtraActions\$LocalStatsAction"),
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

@Suppress("unused")
val megaFeaturePackPatch = patch(
    name = "NewX: RE feature pack A-AD",
    description = "All client-feasible features from the 2026-12-18 X reverse-engineering reports, " +
        "each with its own Advanced toggle: Swiss privacy total, Swiss WebView cage, group chat " +
        "media harvest, anti-tracking, relay kill-switch, hide seen, PiP/audio-only, debug menu, " +
        "Grok translate/Imagine presets, video quality, copy post text, hide metrics, DM ghost, " +
        "Spaces/XChat extras, flag " +
        "presets, bulk download, media vault, text-only saver, scheduler, regex filter, local " +
        "analytics, encrypted backup, sports hubs and multi-account vault. Permission " +
        "diet/payments (AD) is the separate opt-in patch \"NewX: Permission diet and " +
        "payments off\". " +
        "Server-gated features are not opened. Only the Swiss <queries> strip applies " +
        "at patch time.",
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
        // Batch D capture: timeline pass hook + post text/author bridges.
        newXTimelineFilterPatch,
        newXTimelineTextModelAdapterPatch,
    )

    newXSettings {
        // Batch A "Hemat Kuota" (data saver, order 550 category): registered
        // inside this pack so the existing CI selection
        // (-e "NewX: RE feature pack A-AD" in .github/workflows/patch-x.yml)
        // includes it without a new patch entry. All default OFF; the
        // interceptor lives in MegaQuota and runs before the Swiss relay.
        category(Categories.QUOTA) {
            action(
                id = "newx.quota.video_cap",
                strings = settingStrings("piko_newx_quota_video_cap"),
                order = 100,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaQuota\$VideoCapAction;",
            )
            toggle(
                id = "newx.quota.audio_only",
                strings = settingStrings("piko_newx_quota_audio_only"),
                order = 110,
                defaultValue = false,
                rebootApp = false,
            )
            action(
                id = "newx.quota.image_cap",
                strings = settingStrings("piko_newx_quota_image_cap"),
                order = 120,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaQuota\$ImageCapAction;",
            )
            toggle(
                id = "newx.quota.no_autoplay_prefetch",
                strings = settingStrings("piko_newx_quota_no_autoplay_prefetch"),
                order = 130,
                defaultValue = false,
                rebootApp = true,
            )
            toggle(
                id = "newx.quota.text_only",
                strings = settingStrings("piko_newx_quota_text_only"),
                order = 140,
                defaultValue = false,
                rebootApp = false,
            )
            action(
                id = "newx.quota.daily_budget",
                strings = settingStrings("piko_newx_quota_daily_budget"),
                order = 150,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaQuota\$DailyBudgetAction;",
            )
            toggle(
                id = "newx.quota.meter",
                strings = settingStrings("piko_newx_quota_meter"),
                order = 160,
                defaultValue = false,
                rebootApp = false,
            )
            action(
                id = "newx.quota.meter_report",
                strings = settingStrings("piko_newx_quota_meter_report"),
                order = 170,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaQuota\$MeterReportAction;",
            )
            toggle(
                id = "newx.quota.download_smallest",
                strings = settingStrings("piko_newx_quota_download_smallest"),
                order = 180,
                defaultValue = false,
                rebootApp = false,
            )
            toggle(
                id = "newx.quota.block_telemetry_media",
                strings = settingStrings("piko_newx_quota_block_telemetry_media"),
                order = 190,
                defaultValue = false,
                rebootApp = false,
            )
        }
        category(Categories.ADVANCED) {
            MEGA_TOGGLES.forEach { mega ->
                toggle(
                    id = "newx.advanced.${mega.suffix}",
                    strings = settingStrings("piko_newx_${mega.suffix}"),
                    order = mega.order,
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
            // AB entry points (orders 750-753), gated by the AB toggle (718):
            // real runtime icon switching, on-device ML Kit OCR, the bundled
            // x-games, and Grok voice component switching. None of these is
            // forced at patch time any more.
            action(
                id = "newx.advanced.mega_app_icon_picker",
                strings = settingStrings("piko_newx_mega_app_icon_picker"),
                order = 750,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaCosmeticsActions\$AppIconPickerAction;",
            )
            action(
                id = "newx.advanced.mega_ocr_image",
                strings = settingStrings("piko_newx_mega_ocr_image"),
                order = 751,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaOcr\$OcrImageAction;",
            )
            action(
                id = "newx.advanced.mega_x_games",
                strings = settingStrings("piko_newx_mega_x_games"),
                order = 752,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaGamesActions\$XGamesAction;",
            )
            action(
                id = "newx.advanced.mega_grok_voice_components",
                strings = settingStrings("piko_newx_mega_grok_voice_components"),
                order = 753,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaCosmeticsActions\$GrokVoiceAction;",
            )
            // X 12.53 flag presets, after the 731-734 entry actions.
            MEGA_CATALOG_TOGGLES.forEach { mega ->
                toggle(
                    id = "newx.advanced.${mega.suffix}",
                    strings = settingStrings("piko_newx_${mega.suffix}"),
                    order = mega.order,
                    defaultValue = mega.default,
                    rebootApp = mega.reboot,
                )
            }
            action(
                id = "newx.advanced.mega_catalog_copy_media_links",
                strings = settingStrings("piko_newx_mega_catalog_copy_media_links"),
                order = 767,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaReportActions\$CopyMediaLinksAction;",
            )
            action(
                id = "newx.advanced.mega_catalog_perf_diagnostics",
                strings = settingStrings("piko_newx_mega_catalog_perf_diagnostics"),
                order = 768,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaReportActions\$PerfDiagnosticsAction;",
            )
            MEGA_1253_TOGGLES.forEach { mega ->
                toggle(
                    id = "newx.advanced.${mega.suffix}",
                    strings = settingStrings("piko_newx_${mega.suffix}"),
                    order = mega.order,
                    defaultValue = mega.default,
                    rebootApp = mega.reboot,
                )
            }
            // Batch B (2026-12-21): curated Post details sheet (order
            // 800). Reuses the Browse Tweet Object post-menu carrier;
            // while ON that menu row reads "Post details" and shows
            // exact counts, expanded URLs, verified type, disclosure,
            // media variants, poll and withheld fields already in the
            // client model. Default OFF, read live, no reboot.
            toggle(
                id = "newx.advanced.mega_post_details",
                strings = settingStrings("piko_newx_mega_post_details"),
                order = 800,
                defaultValue = false,
                rebootApp = false,
            )
            // Chat websocket fix (2026-12-21): chat-ws cannot upgrade
            // through the HTTP relay worker (426, send dies). Default ON
            // sends websocket upgrades direct; API stays relayed.
            toggle(
                id = "newx.advanced.mega_chat_ws_direct",
                strings = settingStrings("piko_newx_mega_chat_ws_direct"),
                order = 801,
                defaultValue = true,
                rebootApp = false,
            )
            // Batch C (2026-12-21): local ML tools + extras, orders
            // 820-828. The batch toggle (820) gates actions 821-826;
            // biometric app-lock has its own toggle (827) and lock-now
            // action (828). All default OFF, all read live, no reboot.
            toggle(
                id = "newx.advanced.mega_batch_ml_tools",
                strings = settingStrings("piko_newx_mega_batch_ml_tools"),
                order = 820,
                defaultValue = false,
                rebootApp = false,
            )
            action(
                id = "newx.advanced.mega_batch_face_blur",
                strings = settingStrings("piko_newx_mega_batch_face_blur"),
                order = 821,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchMl\$FaceBlurAction;",
            )
            action(
                id = "newx.advanced.mega_batch_barcode_scan",
                strings = settingStrings("piko_newx_mega_batch_barcode_scan"),
                order = 822,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchMl\$BarcodeScanAction;",
            )
            action(
                id = "newx.advanced.mega_batch_bucket_viewer",
                strings = settingStrings("piko_newx_mega_batch_bucket_viewer"),
                order = 823,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaBatchExtras\$BucketViewerAction;",
            )
            action(
                id = "newx.advanced.mega_batch_storage_inventory",
                strings = settingStrings("piko_newx_mega_batch_storage_inventory"),
                order = 824,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaBatchExtras\$StorageInventoryAction;",
            )
            action(
                id = "newx.advanced.mega_batch_soundboard",
                strings = settingStrings("piko_newx_mega_batch_soundboard"),
                order = 825,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaBatchExtras\$SoundboardAction;",
            )
            action(
                id = "newx.advanced.mega_batch_playground",
                strings = settingStrings("piko_newx_mega_batch_playground"),
                order = 826,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaBatchExtras\$PlaygroundAction;",
            )
            toggle(
                id = "newx.advanced.mega_batch_ml_app_lock",
                strings = settingStrings("piko_newx_mega_batch_ml_app_lock"),
                order = 827,
                defaultValue = false,
                rebootApp = false,
            )
            action(
                id = "newx.advanced.mega_batch_app_lock_now",
                strings = settingStrings("piko_newx_mega_batch_app_lock_now"),
                order = 828,
                handlerClassDescriptor =
                    "${MEGA_PACKAGE}MegaBatchExtras\$AppLockNowAction;",
            )
            // Batch D toggles (840-842) + actions (843-853), all default OFF.
            MEGA_BATCHD_TOGGLES.forEach { mega ->
                toggle(
                    id = "newx.advanced.${mega.suffix}",
                    strings = settingStrings("piko_newx_${mega.suffix}"),
                    order = mega.order,
                    defaultValue = mega.default,
                    rebootApp = mega.reboot,
                )
            }
            action(
                id = "newx.advanced.mega_batchd_view_cache",
                strings = settingStrings("piko_newx_mega_batchd_view_cache"),
                order = 843,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$ViewCacheAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_search_cache",
                strings = settingStrings("piko_newx_mega_batchd_search_cache"),
                order = 844,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$SearchCacheAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_edit_diff",
                strings = settingStrings("piko_newx_mega_batchd_edit_diff"),
                order = 845,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$EditDiffAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_export_json",
                strings = settingStrings("piko_newx_mega_batchd_export_json"),
                order = 846,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$ExportJsonAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_export_csv",
                strings = settingStrings("piko_newx_mega_batchd_export_csv"),
                order = 847,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$ExportCsvAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_export_rss",
                strings = settingStrings("piko_newx_mega_batchd_export_rss"),
                order = 848,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$ExportRssAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_summary",
                strings = settingStrings("piko_newx_mega_batchd_summary"),
                order = 849,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$SummaryAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_snapshot",
                strings = settingStrings("piko_newx_mega_batchd_snapshot"),
                order = 850,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$SnapshotAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_archive_accounts",
                strings = settingStrings("piko_newx_mega_batchd_archive_accounts"),
                order = 851,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$ArchiveAccountsAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_webhook_setup",
                strings = settingStrings("piko_newx_mega_batchd_webhook_setup"),
                order = 852,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$WebhookSetupAction;",
            )
            action(
                id = "newx.advanced.mega_batchd_clear_cache",
                strings = settingStrings("piko_newx_mega_batchd_clear_cache"),
                order = 853,
                handlerClassDescriptor = "${MEGA_PACKAGE}MegaBatchDActions\$ClearCacheAction;",
            )
            // Batch E (orders 870-891): toggles and their entry actions
            // interleaved by order so each action sits under its toggle.
            val extraByOrder = (
                MEGA_EXTRA_TOGGLES.map { it.order to it } +
                    MEGA_EXTRA_ACTIONS.map { it.order to it }
                ).sortedBy { it.first }
            extraByOrder.forEach { (_, item) ->
                when (item) {
                    is MegaToggle -> toggle(
                        id = "newx.advanced.${item.suffix}",
                        strings = settingStrings("piko_newx_${item.suffix}"),
                        order = item.order,
                        defaultValue = item.default,
                        rebootApp = item.reboot,
                    )
                    is MegaExtraAction -> action(
                        id = "newx.advanced.${item.suffix}",
                        strings = settingStrings("piko_newx_${item.suffix}"),
                        order = item.order,
                        handlerClassDescriptor = "${MEGA_PACKAGE}${item.handler};",
                    )
                }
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

        // Manifest: Q strip <queries> only. AD permission diet/payments is
        // the separate opt-in patch (PermissionDietPatch.kt); AB icon
        // aliases and Grok voice components stay at their manifest default
        // (disabled) until the user switches them at runtime (orders
        // 750/753), instead of enabling every launcher alias at patch time.
        var queriesRemoved = 0
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement
            val queries = manifest.getElementsByTagName("queries")
            for (i in queries.length - 1 downTo 0) {
                val element = queries.item(i) as Element
                element.parentNode.removeChild(element)
                queriesRemoved++
            }
            // E undo delay + batch E ghost compose: notification/alarm
            // actions target these receivers (explicit intents,
            // exported=false), following the NewX crash-log pattern.
            val receiverNames = listOf(
                "app.morphe.extension.newx.mega.MegaUndoCancelReceiver",
                "app.morphe.extension.newx.mega.MegaExtraReceiver",
            )
            val existingReceivers = manifest.getElementsByTagName("receiver")
            val declaredReceivers = mutableSetOf<String>()
            for (i in 0 until existingReceivers.length) {
                val element = existingReceivers.item(i) as Element
                declaredReceivers.add(element.getAttribute("android:name"))
            }
            val applicationElement =
                manifest.getElementsByTagName("application").item(0) as? Element
            if (applicationElement != null) {
                for (receiverName in receiverNames) {
                    if (receiverName in declaredReceivers) continue
                    val receiver = document.createElement("receiver")
                    receiver.setAttribute("android:name", receiverName)
                    receiver.setAttribute("android:exported", "false")
                    applicationElement.appendChild(receiver)
                }
            }
        }
        println("Mega pack manifest: queriesRemoved=$queriesRemoved")
    }
}
