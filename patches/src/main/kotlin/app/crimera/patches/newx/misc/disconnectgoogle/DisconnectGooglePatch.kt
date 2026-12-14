package app.crimera.patches.newx.misc.disconnectgoogle

import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.returnEarly
import org.w3c.dom.Element

/**
 * Cuts X off from Google Play services entirely, push included:
 *
 * - Manifest: Play services / Play Core / datatransport components and the
 *   FCM messaging service are removed, so push notifications stop.
 * - Firebase itself stays initialized locally: FirebaseInitProvider /
 *   XFirebaseInitProvider, ComponentDiscoveryService, and the
 *   com.google.firebase.components:* registrar meta-data are kept, because
 *   XApplication.onCreate dereferences FirebaseCrashlytics and crashes with
 *   "FirebaseCrashlytics component is not present" when they are removed.
 *   ComponentDiscoveryService must survive because the registrar meta-data
 *   elements are nested inside it.
 *   Data collection/deactivation flags are set via meta-data (Crashlytics,
 *   Analytics, Performance, Sessions, ads ID, messaging auto-init all off),
 *   so nothing uploads.
 * - Permissions: AD_ID and the C2DM receive permission are removed.
 * - Bytecode: GoogleApiAvailability reports SERVICE_DISABLED, so GMS
 *   clients (fused location, integrity, maps, ads) fail closed instead of
 *   talking to Play services. Location then falls back to LocationManager.
 *   Crashlytics DataCollectionArbiter.isAutomaticDataCollectionEnabled() is
 *   also forced to return false so X's startup call to
 *   setCrashlyticsCollectionEnabled(true) cannot re-enable collection.
 *
 * Trade-offs are intentional: no push notifications, no Play Integrity
 * token, no Google Maps tiles, no Firebase analytics/crash upload.
 */

private val GOOGLE_COMPONENT_PREFIXES = listOf(
    "com.google.firebase.",
    "com.google.android.gms.",
    "com.google.android.play.",
    "com.google.android.datatransport.",
)

/** Entries that must survive or FirebaseApp never initializes and X crashes at launch. */
private fun isKeptFirebaseEntry(tag: String, name: String): Boolean =
    (tag == "provider" && (name == "com.google.firebase.provider.FirebaseInitProvider" ||
        name == "com.x.android.firebase.XFirebaseInitProvider")) ||
        (tag == "service" && name == "com.google.firebase.components.ComponentDiscoveryService") ||
        (tag == "meta-data" && (name.startsWith("com.google.firebase.components:") ||
            // Inert declarations other Google code looks up by name; see
            // KEPT_GOOGLE_META_DATA.
            name in KEPT_GOOGLE_META_DATA))

/**
 * Inert meta-data declarations kept so name lookups do not crash:
 * - com.google.android.gms.version: GMS clients throw
 *   GooglePlayServicesMissingManifestValueException on a handler thread
 *   when absent, even though availability reports SERVICE_DISABLED
 *   (observed crash on X 12.51).
 * - The rest are version/flag/class-name declarations read by Ads, Cast,
 *   Wallet, Play Billing, module-dependency and datatransport discovery
 *   code. Keeping the declaration does not enable the service: the
 *   components are removed and Play services reports SERVICE_DISABLED.
 */
private val KEPT_GOOGLE_META_DATA = setOf(
    "com.google.android.gms.version",
    "com.google.android.gms.ads.APPLICATION_ID",
    "com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME",
    "com.google.android.gms.metadata.MODULE_DEPENDENCIES",
    "com.google.android.gms.wallet.api.enabled",
    "com.google.android.play.billingclient.version",
    "backend:com.google.android.datatransport.cct.CctBackendFactory",
)

private val FIREBASE_DISABLED_META_DATA = mapOf(
    "firebase_data_collection_default_enabled" to "false",
    "firebase_crashlytics_collection_enabled" to "false",
    "firebase_analytics_collection_enabled" to "false",
    "firebase_analytics_collection_deactivated" to "true",
    "firebase_performance_collection_enabled" to "false",
    "firebase_performance_collection_deactivated" to "true",
    "firebase_sessions_enabled" to "false",
    "google_analytics_adid_collection_enabled" to "false",
    "google_analytics_automatic_screen_reporting_enabled" to "false",
    "google_analytics_default_allow_analytics_storage" to "false",
    "google_analytics_default_allow_ad_storage" to "false",
    "google_analytics_default_allow_ad_user_data" to "false",
    "google_analytics_default_allow_ad_personalization_signals" to "false",
    "firebase_messaging_auto_init_enabled" to "false",
    "firebase_messaging_notification_delegation_enabled" to "false",
)

private val GOOGLE_PERMISSIONS = setOf(
    "com.google.android.gms.permission.AD_ID",
    "com.google.android.c2dm.permission.RECEIVE",
)

private object GoogleApiAvailabilityFingerprint : Fingerprint(
    definingClass = "Lcom/google/android/gms/common/GoogleApiAvailability;",
    name = "isGooglePlayServicesAvailable",
    returnType = "I",
    parameters = listOf("Landroid/content/Context;"),
)

private object GoogleApiAvailabilityWithVersionFingerprint : Fingerprint(
    definingClass = "Lcom/google/android/gms/common/GoogleApiAvailability;",
    name = "isGooglePlayServicesAvailable",
    returnType = "I",
    parameters = listOf("Landroid/content/Context;", "I"),
)

private object CrashlyticsDataCollectionLogFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("Z"),
    filters = listOf(
        string("firebase_crashlytics_collection_enabled manifest flag"),
        string("Crashlytics automatic data collection "),
    ),
)

@Suppress("unused")
val disconnectGooglePatch = patch(
    name = "Disconnect Google",
    description = "Cuts X off from Google Play services entirely: removes FCM push, " +
        "Play Integrity, fused location, ads ID and analytics components, disables Firebase " +
        "data collection, and reports Play services as disabled. Push notifications will stop working.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    execute {
        // GMS clients check availability first; report SERVICE_DISABLED (3)
        // so they fail closed instead of connecting to Play services.
        GoogleApiAvailabilityFingerprint.methodOrNull?.returnEarly(3)
        GoogleApiAvailabilityWithVersionFingerprint.methodOrNull?.returnEarly(3)

        // Force Crashlytics DataCollectionArbiter.isAutomaticDataCollectionEnabled()
        // to return false so X's startup setCrashlyticsCollectionEnabled(true) call
        // cannot re-enable Crashlytics upload or settings fetches.
        var crashlyticsCollectionForcedOff = false
        val arbiterLogMatch = CrashlyticsDataCollectionLogFingerprint.matchAllOrNull()?.singleOrNull()
        if (arbiterLogMatch != null) {
            val arbiterClass = mutableClassDefBy(arbiterLogMatch.originalClassDef.type)
            val isEnabledMethod = arbiterClass.methods.singleOrNull {
                it.returnType == "Z" && it.parameterTypes.isEmpty()
            }
            if (isEnabledMethod != null) {
                isEnabledMethod.returnEarly(false)
                crashlyticsCollectionForcedOff = true
            }
        }

        var removed = 0
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement

            // Remove Google permissions (ads ID, push receive).
            val usesPermissions = manifest.getElementsByTagName("uses-permission")
            for (i in usesPermissions.length - 1 downTo 0) {
                val element = usesPermissions.item(i) as Element
                if (element.getAttribute("android:name") in GOOGLE_PERMISSIONS) {
                    element.parentNode.removeChild(element)
                    removed++
                }
            }

            // Remove every Google component declaration, except the Firebase
            // init provider, ComponentDiscoveryService, and component registrars X needs to launch.
            for (tag in listOf("service", "receiver", "provider", "activity", "activity-alias", "meta-data")) {
                val elements = manifest.getElementsByTagName(tag)
                for (i in elements.length - 1 downTo 0) {
                    val element = elements.item(i) as Element
                    val name = element.getAttribute("android:name")
                    val isMessagingService = tag == "service" &&
                        element.getElementsByTagName("action").let { actions ->
                            (0 until actions.length).any { index ->
                                (actions.item(index) as Element)
                                    .getAttribute("android:name") == "com.google.firebase.MESSAGING_EVENT"
                            }
                        }
                    if ((GOOGLE_COMPONENT_PREFIXES.any { name.startsWith(it) } || isMessagingService) &&
                        !isKeptFirebaseEntry(tag, name)
                    ) {
                        element.parentNode.removeChild(element)
                        removed++
                    }
                }
            }

            // Disable Firebase data collection: Crashlytics/Analytics stay
            // initialized locally but never upload; messaging never auto-inits.
            val application = manifest.getElementsByTagName("application").item(0) as Element
            val metaData = application.getElementsByTagName("meta-data")
            for (i in metaData.length - 1 downTo 0) {
                val element = metaData.item(i) as Element
                if (element.getAttribute("android:name") in FIREBASE_DISABLED_META_DATA) {
                    element.parentNode.removeChild(element)
                }
            }
            for ((name, value) in FIREBASE_DISABLED_META_DATA) {
                val element = document.createElement("meta-data")
                element.setAttribute("android:name", name)
                element.setAttribute("android:value", value)
                application.appendChild(element)
            }
        }
        println(
            "Disconnect Google: removed $removed manifest entries, Firebase collection disabled, " +
                "CrashlyticsDataCollectionArbiter forced off=$crashlyticsCollectionForcedOff",
        )
        check(removed > 0) { "Disconnect Google: no Google components found in the manifest of this X version" }
    }
}
