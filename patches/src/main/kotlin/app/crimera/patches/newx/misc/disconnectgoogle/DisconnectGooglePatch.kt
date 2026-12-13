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
 * - Manifest: every Firebase / Play services / Play Core component
 *   (services, receivers, providers, activities, meta-data) is removed,
 *   including the FCM messaging service, so push notifications stop.
 * - Permissions: AD_ID and the C2DM receive permission are removed.
 * - Bytecode: GoogleApiAvailability reports SERVICE_DISABLED, so GMS
 *   clients (fused location, integrity, maps, ads) fail closed instead of
 *   talking to Play services. Location then falls back to LocationManager.
 *
 * Trade-offs are intentional: no push notifications, no Play Integrity
 * token, no Google Maps tiles, no Firebase analytics/crash reporting.
 */

private val GOOGLE_COMPONENT_PREFIXES = listOf(
    "com.google.firebase.",
    "com.google.android.gms.",
    "com.google.android.play.",
    "com.google.android.datatransport.",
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
    description = "Cuts X off from Google Play services entirely: removes Firebase, FCM push, " +
        "Play Integrity, fused location, ads ID and analytics components, and reports Play " +
        "services as disabled. Push notifications will stop working.",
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

            // Remove every Google component declaration.
            for (tag in listOf("service", "receiver", "provider", "activity", "activity-alias", "meta-data")) {
                val elements = manifest.getElementsByTagName(tag)
                for (i in elements.length - 1 downTo 0) {
                    val element = elements.item(i) as Element
                    val name = element.getAttribute("android:name")
                    if (GOOGLE_COMPONENT_PREFIXES.any { name.startsWith(it) }) {
                        element.parentNode.removeChild(element)
                        removed++
                    }
                }
            }
        }
        println("Disconnect Google: removed $removed manifest entries")
        check(removed > 0) { "Disconnect Google: no Google components found in the manifest of this X version" }
    }
}
