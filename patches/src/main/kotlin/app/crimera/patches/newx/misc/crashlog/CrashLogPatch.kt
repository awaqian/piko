package app.crimera.patches.newx.misc.crashlog

import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.misc.extension.newXInitHook
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch

private object XApplicationOnCreateFingerprint : Fingerprint(
    definingClass = "Lcom/x/android/XApplication;",
    name = "onCreate",
    returnType = "V",
    parameters = emptyList(),
)

@Suppress("unused")
val crashLogPatch = patch(
    name = "Crash log to Download",
    description = "Writes crash stack traces to Download/x-piko-logs/ so errors can be " +
        "inspected and fixed without logcat.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    execute {
        // Install the handler before anything else in Application.onCreate
        // runs, so even launch crashes are captured. p0 is the application.
        // If the class is renamed in some version, skip gracefully.
        val target = XApplicationOnCreateFingerprint.methodOrNull
            ?: newXInitHook.fingerprint.method
        target.addInstructions(
            0,
            "invoke-static { p0 }, " +
                "Lapp/morphe/extension/newx/crashlog/CrashLogger;->install(Landroid/content/Context;)V",
        )
    }
}
