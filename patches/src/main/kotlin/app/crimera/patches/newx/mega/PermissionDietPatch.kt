/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.mega

import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import org.w3c.dom.Element

/**
 * AD, split out of the mega pack (2026-12-21): the permission diet used to be
 * applied at patch time whenever "NewX: RE feature pack A-AD" was selected,
 * while its in-app toggle (`mega_permission_diet`, default OFF) controlled
 * nothing. A manifest edit cannot be undone by a runtime toggle, so the diet
 * is now its own explicitly selected patch, default OFF: selecting the mega
 * pack alone no longer removes any permission or payments component, and
 * selecting this patch is the one clear opt-in. To undo it, rebuild without
 * this patch.
 *
 * Effects, all manifest-only:
 * - Removes contacts/calendar/phone-state/overlay/coarse-location/
 *   screen-capture permissions. Features needing them (contact sync,
 *   calendar, phone-state identity, coarse location) will fail closed.
 * - Disables payments/KYC vendor components (Stripe, Plaid, Persona,
 *   Socure, VeryGoodSecurity, Pinwheel, X payments). X Money / checkout /
 *   identity verification flows that need them will not work.
 * - Forces Sentry send-default-PII meta-data off.
 */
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
val permissionDietPatch = patch(
    name = "NewX: Permission diet and payments off",
    description = "Patch-time opt-in (AD): removes contacts, calendar, phone-state, overlay, " +
        "coarse-location and screen-capture permissions, disables payments/KYC vendor " +
        "components (Stripe, Plaid, Persona, Socure, VeryGoodSecurity, Pinwheel, X payments) " +
        "and forces Sentry PII off. Features needing those permissions and X Money/checkout/" +
        "identity-verification flows will not work. This is a manifest change: there is no " +
        "in-app toggle for it, rebuild without this patch to undo. Not applied by the mega " +
        "feature pack.",
    default = false,
) {
    unsupportedOnMount(default = false)
    compatibleWith(COMPATIBILITY_NEW_X)
    category("NewX patches")

    execute {
        var permissionsRemoved = 0
        var componentsDisabled = 0
        var sentryPiiForcedOff = 0
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement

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
                    if (PAYMENTS_COMPONENT_PREFIXES.any { name.startsWith(it) } &&
                        element.getAttribute("android:enabled") != "false"
                    ) {
                        element.setAttribute("android:enabled", "false")
                        componentsDisabled++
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
                        name.contains("pii", ignoreCase = true) &&
                        element.getAttribute("android:value") != "false"
                    ) {
                        element.setAttribute("android:value", "false")
                        sentryPiiForcedOff++
                    }
                }
            }
        }
        println(
            "Permission diet: permissionsRemoved=$permissionsRemoved " +
                "componentsDisabled=$componentsDisabled sentryPiiForcedOff=$sentryPiiForcedOff",
        )
        check(permissionsRemoved + componentsDisabled + sentryPiiForcedOff > 0) {
            "Permission diet: no diet permissions, payments components or Sentry PII " +
                "meta-data found in the manifest of this X version"
        }
    }
}
