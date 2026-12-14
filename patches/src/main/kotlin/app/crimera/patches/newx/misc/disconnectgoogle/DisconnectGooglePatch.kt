package app.crimera.patches.newx.misc.disconnectgoogle

import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.returnEarly
import org.w3c.dom.Element

/**
 * Cuts X off from Google Play services entirely, push included:
 *
 * - Manifest: Play services / Play Core / datatransport components and the
 *   FCM messaging service are removed, so push notifications stop.
 * - Firebase itself stays initialized locally: FirebaseInitProvider and the
 *   com.google.firebase.components:* registrar meta-data are kept, because
 *   XApplication.onCreate dereferences FirebaseCrashlytics and crashes with
 *   "FirebaseCrashlytics component is not present" when they are removed.
 *   Data collection is disabled instead via meta-data flags (Crashlytics,
 *   Analytics, ads ID, messaging auto-init all off), so nothing uploads.
 * - Permissions: AD_ID and the C2DM receive permission are removed.
 * - Bytecode: GoogleApiAvailability reports SERVICE_DISABLED, so GMS
 *   clients (fused location, integrity, maps, ads) fail closed instead of
 *   talking to Play services. Location then falls back to LocationManager.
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
    (tag == "provider" && name == "com.google.firebase.provider.FirebaseInitProvider") ||
        (tag == "meta-data" && name.startsWith("com.google.firebase.components:"))

private val COLLECTION_DISABLED_META_DATA = listOf(
    "firebase_crashlytics_collection_enabled",
    "firebase_analytics_collection_enabled",
    "google_analytics_adid_collection_enabled",
    "firebase_messaging_auto_init_enabled",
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
            // init provider and component registrars X needs to launch.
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
                if (element.getAttribute("android:name") in COLLECTION_DISABLED_META_DATA) {
                    element.parentNode.removeChild(element)
                }
            }
            for (name in COLLECTION_DISABLED_META_DATA) {
                val element = document.createElement("meta-data")
                element.setAttribute("android:name", name)
                element.setAttribute("android:value", "false")
                application.appendChild(element)
            }
        }
        println("Disconnect Google: removed $removed manifest entries, Firebase collection disabled")
        check(removed > 0) { "Disconnect Google: no Google components found in the manifest of this X version" }
    }
}
