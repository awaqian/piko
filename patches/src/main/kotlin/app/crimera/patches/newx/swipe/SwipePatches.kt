package app.crimera.patches.newx.swipe

/*
 * Swipe patches for the X video viewer, taken from the "X Swipe Patches" bundle
 * (version 1.5.9) by richomeless, licensed GPLv3:
 * https://github.com/richomeless/x-swipe-patch
 * Integrated into the NewX patch set: compatibility is COMPATIBILITY_NEW_X
 * (any X version) and the extension code lives in extensions/newx.
 */


import app.crimera.patches.common.requireAtMostOne
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAllOrNull
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS = "Lapp/morphe/extension/newx/xswipe/SwipeFullscreenPatch"
private const val AMBIENT_CLASS = "Lapp/morphe/extension/newx/xswipe/AmbientGlow"
private const val ORIENTATION_CLASS = "Lapp/morphe/extension/newx/xswipe/OrientationFollow"
private const val AUDIO_BYPASS_CLASS = "Lapp/morphe/extension/newx/xswipe/AudioFocusBypass;"
private const val AUDIO_MANAGER = "Landroid/media/AudioManager;"
private const val SETTINGS_CLASS = "Lapp/morphe/extension/newx/xswipe/SwipeSettings;"
private const val PIKO_SETTINGS_REGISTRY = "Lapp/morphe/extension/crimera/settings/SettingsRegistry;"


/**
 * Event handler of the X video viewer. R8 merges many lambdas / method references into one
 * class; a byte tag picks which one an instance is, and the extension keeps only the
 * viewer's tag. Names and tags change every release, so each known shape is tried and
 * exactly one must match:
 *
 * - 12.50.0-prod.01: ai.x.grok.bots.rendercards.a4, 9 captured objects + tag, viewer tag 7
 *   (the default branch of a4.invoke, the one that compares with the h7 event).
 *   (12.48.1 used androidx.compose.runtime.p2 with 9 typed parameters.)
 * - 12.51.0-prod.01: com.x.video.tab.mc, a merged FunctionReferenceImpl whose generic
 *   constructor is (arity, receiver, owner class, name, signature, flags, tag). The
 *   viewer's handler is constructed in the viewer composable as
 *   `handleEvent(Lcom/x/video/tab/VideoTabEvent;)V` with tag 2; mc.invoke case 2 casts
 *   the argument to the VideoTabEvent interface (Lcom/x/video/tab/ba;) and forwards it to
 *   the viewer's handleEvent. The other tags are unrelated method references.
 * - 12.53.0-prod.01: same generic constructor shape, merged into
 *   com.x.ui.common.media.editor.captions.tray.i. The viewer composable
 *   (Lcom/x/video/tab/de;->S) constructs it as
 *   `handleEvent(Lcom/x/video/tab/VideoTabEvent;)V` with tag 27 (0x1b); i.invoke
 *   packed-switch case 27 casts the argument to the VideoTabEvent interface
 *   (Lcom/x/video/tab/ib;) and forwards it to Lcom/x/video/tab/s0;->m(ib)V.
 */
private object ViewerHandlerConstructorFingerprint : Fingerprint(
    definingClass = "Lai/x/grok/bots/rendercards/a4;",
    name = "<init>",
    returnType = "V",
    parameters = listOf(
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "Ljava/lang/Object;",
        "B",
    ),
)

private object ViewerHandlerConstructorFingerprint1251 : Fingerprint(
    definingClass = "Lcom/x/video/tab/mc;",
    name = "<init>",
    returnType = "V",
    parameters = listOf(
        "I",
        "Ljava/lang/Object;",
        "Ljava/lang/Class;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "I",
        "B",
    ),
)

private object ViewerHandlerConstructorFingerprint1253 : Fingerprint(
    definingClass = "Lcom/x/ui/common/media/editor/captions/tray/i;",
    name = "<init>",
    returnType = "V",
    parameters = listOf(
        "I",
        "Ljava/lang/Object;",
        "Ljava/lang/Class;",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "I",
        "B",
    ),
)

/**
 * The "orientation toggled" (fullscreen button) event singleton, resolved by its Kotlin
 * object name rather than its obfuscated class: h7 in 12.50, v7 in 12.51, w8 in 12.53, all with the
 * singleton in a static self-typed field `a`. The per-shape descriptor below is only a
 * fallback if a build strips the toString name.
 */
private object OrientationToggledEventFingerprint : Fingerprint(
    definingClass = "Lcom/x/video/tab/",
    name = "toString",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
    filters = listOf(string("OrientationToggled")),
)

/** One merged-handler shape: constructor fingerprint, viewer tag, tag register, event fallback. */
private class ViewerHandlerShape(
    val fingerprint: Fingerprint,
    val tag: Int,
    val tagRegister: Int,
    val eventField: String,
)

private val VIEWER_HANDLER_SHAPES = listOf(
    ViewerHandlerShape(
        fingerprint = ViewerHandlerConstructorFingerprint,
        tag = 7,
        tagRegister = 10,
        eventField = "Lcom/x/video/tab/h7;->a:Lcom/x/video/tab/h7;",
    ),
    ViewerHandlerShape(
        fingerprint = ViewerHandlerConstructorFingerprint1251,
        tag = 2,
        tagRegister = 7,
        eventField = "Lcom/x/video/tab/v7;->a:Lcom/x/video/tab/v7;",
    ),
    ViewerHandlerShape(
        fingerprint = ViewerHandlerConstructorFingerprint1253,
        tag = 27,
        tagRegister = 7,
        eventField = "Lcom/x/video/tab/w8;->a:Lcom/x/video/tab/w8;",
    ),
)

/** Singleton field of the OrientationToggled event object, or the shape's known fallback. */
private fun resolveOrientationToggledEventField(shape: ViewerHandlerShape): String {
    val match = requireAtMostOne(
        "Swipe to fullscreen OrientationToggled event",
        OrientationToggledEventFingerprint.scopedMatchAllOrNull().orEmpty()
            .distinctBy { it.originalClassDef.type },
    ) ?: return shape.eventField
    val eventClass = match.originalClassDef
    val singleton = requireExactlyOne(
        "Swipe to fullscreen OrientationToggled singleton field in ${eventClass.type}",
        eventClass.fields.filter { field ->
            AccessFlags.STATIC.isSet(field.accessFlags) && field.type == eventClass.type
        },
    )
    return "${eventClass.type}->${singleton.name}:${eventClass.type}"
}

private object ApplicationOnCreateFingerprint : Fingerprint(
    definingClass = "Lcom/x/android/XApplication;",
    name = "onCreate",
    returnType = "V",
    parameters = listOf(),
)


@Suppress("unused")
val swipeFullscreenPatch = patch(
    name = "Swipe to fullscreen",
    description = "In the video viewer, swipe up to enter fullscreen landscape and swipe down to return to portrait.",
    default = true
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    execute {
        // 1) Install the touch interceptor when the app starts.
        ApplicationOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $EXTENSION_CLASS;->install(Landroid/app/Application;)V"
        )

        // 2) Capture the viewer event handler and the "orientation toggled" event.
        //    Insert-only before return-void. These constructors have no local registers, so
        //    parameter registers (already stored in fields by then) are reused: p0 = the
        //    handler, the shape's tag register = its tag, p1 = the expected viewer tag and
        //    then the event. The extension keeps only instances with the viewer's tag.
        val (constructorMatch, shape) = requireExactlyOne(
            "Swipe to fullscreen viewer handler constructor",
            VIEWER_HANDLER_SHAPES.flatMap { candidate ->
                candidate.fingerprint.scopedMatchAllOrNull().orEmpty()
                    .map { match -> match to candidate }
            }.distinctBy { (match, _) -> match.originalMethod.toString() },
        )
        val eventField = resolveOrientationToggledEventField(shape)
        val constructor = constructorMatch.method
        val returnIndex = constructor.implementation!!.instructions.count() - 1
        constructor.addInstructions(
            returnIndex,
            // const/16, not const/4: the handler tag is a byte and can exceed the
            // const/4 nibble range (12.53 uses tag 27); const/16 covers every byte tag.
            """
                const/16 p1, ${shape.tag}
                invoke-static {p0, p${shape.tagRegister}, p1}, $EXTENSION_CLASS;->register(Ljava/lang/Object;II)V
                sget-object p1, $eventField
                invoke-static {p1}, $EXTENSION_CLASS;->setEvent(Ljava/lang/Object;)V
            """
        )
    }
}

@Suppress("unused")
val ambientModePatch = patch(
    name = "Ambient mode",
    description = "Soft glow around the video in the X video viewer, using the video's own colours (like Glass Player). Works on its own, without the swipe patch.",
    default = true
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    execute {
        ApplicationOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $AMBIENT_CLASS;->install(Landroid/app/Application;)V"
        )
    }
}

@Suppress("unused")
val followRotationPatch = patch(
    name = "Follow device rotation",
    description = "Fullscreen landscape follows how the phone is held: with the right side of the phone down the video enters reverse landscape, and flipping the phone 180 degrees in fullscreen flips the video with it, both ways. Works together with \"Swipe to fullscreen\".",
    default = true
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    execute {
        ApplicationOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $ORIENTATION_CLASS;->install(Landroid/app/Application;)V"
        )
    }
}

/** One AudioManager audio-focus call that is redirected to AudioFocusBypass. */
private class AudioFocusCall(
    val name: String,
    val parameters: List<String>,
    val returnType: String,
    val staticSignature: String,
)

private val AUDIO_FOCUS_CALLS = listOf(
    AudioFocusCall(
        name = "requestAudioFocus",
        parameters = listOf("Landroid/media/AudioManager\$OnAudioFocusChangeListener;", "I", "I"),
        returnType = "I",
        staticSignature = "requestAudioFocus(Landroid/media/AudioManager;Landroid/media/AudioManager\$OnAudioFocusChangeListener;II)I",
    ),
    AudioFocusCall(
        name = "requestAudioFocus",
        parameters = listOf("Landroid/media/AudioFocusRequest;"),
        returnType = "I",
        staticSignature = "requestAudioFocus(Landroid/media/AudioManager;Landroid/media/AudioFocusRequest;)I",
    ),
    AudioFocusCall(
        name = "abandonAudioFocus",
        parameters = listOf("Landroid/media/AudioManager\$OnAudioFocusChangeListener;"),
        returnType = "I",
        staticSignature = "abandonAudioFocus(Landroid/media/AudioManager;Landroid/media/AudioManager\$OnAudioFocusChangeListener;)I",
    ),
    AudioFocusCall(
        name = "abandonAudioFocusRequest",
        parameters = listOf("Landroid/media/AudioFocusRequest;"),
        returnType = "I",
        staticSignature = "abandonAudioFocusRequest(Landroid/media/AudioManager;Landroid/media/AudioFocusRequest;)I",
    ),
)

/** The audio-focus call an instruction makes on AudioManager, or null if it is not one. */
private fun audioFocusCallOf(instruction: Any): AudioFocusCall? {
    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference ?: return null
    if (reference.definingClass != AUDIO_MANAGER) return null
    val parameters = reference.parameterTypes.map { it.toString() }
    return AUDIO_FOCUS_CALLS.firstOrNull { it.name == reference.name && it.parameters == parameters }
}

@Suppress("unused")
val keepAudioPlayingPatch = patch(
    name = "Keep audio playing",
    description = "X videos no longer take audio focus from other apps and no longer stop when another app plays audio, so X can play together with music, other players or MixedAudio.",
    default = true
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch)

    execute {
        // Every call to AudioManager.requestAudioFocus / abandonAudioFocus in the whole app is
        // redirected to AudioFocusBypass (matched by the framework call, never obfuscated), so no
        // player, ad or library path can still ask the system for focus. Each call is replaced in
        // place by an invoke-static with the same registers (the receiver becomes the first
        // argument), so the code after it is untouched.
        var replaced = 0

        classDefForEach { classDef ->
            // AudioFocusBypass makes the real calls itself when its switch is off; never rewrite those.
            if (classDef.type == AUDIO_BYPASS_CLASS) return@classDefForEach
            val hasCall = classDef.methods.any { method ->
                method.implementation?.instructions?.any { audioFocusCallOf(it) != null } == true
            }
            if (!hasCall) return@classDefForEach

            for (method in mutableClassDefBy(classDef).methods) {
                val instructions = method.implementation?.instructions?.toList() ?: continue
                for ((index, instruction) in instructions.withIndex()) {
                    val call = audioFocusCallOf(instruction) ?: continue
                    val target = "$AUDIO_BYPASS_CLASS->${call.staticSignature}"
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
                }
            }
        }

        // Fail loudly instead of producing an APK where nothing changed.
        check(replaced > 0) { "Keep audio playing: no AudioManager audio-focus call found in this X version" }
    }
}

/** Strings of the "Swipe Patches" section. Piko reads them by resource name. */
private val SETTINGS_STRINGS = linkedMapOf(
    "swipepatches_category_title" to "Swipe Patches",
    "swipepatches_category_summary" to "Fullscreen swipe, ambient glow, rotation and audio",
    "swipepatches_group_video_title" to "Video viewer",
    "swipepatches_group_video_summary" to "Gestures and looks of the video viewer",
    "swipepatches_group_audio_title" to "Audio",
    "swipepatches_group_audio_summary" to "How X video sound behaves with other apps",
    "swipepatches_swipe_title" to "Swipe to fullscreen",
    "swipepatches_swipe_summary" to "Swipe up on a video for fullscreen landscape, swipe down to go back",
    "swipepatches_haptic_title" to "Haptic feedback",
    "swipepatches_haptic_summary" to "Vibrate while swiping",
    "swipepatches_ambient_title" to "Ambient mode",
    "swipepatches_ambient_summary" to "Soft glow around the video, using its own colours",
    "swipepatches_rotation_title" to "Follow device rotation",
    "swipepatches_rotation_summary" to "Fullscreen landscape follows how the phone is held",
    "swipepatches_audio_title" to "Keep audio playing",
    "swipepatches_audio_summary" to "Do not take audio focus from other apps or stop when they play audio",
    "swipepatches_duck_title" to "Duck other audio",
    "swipepatches_duck_summary" to "Lower other apps instead of stopping them while an X video plays. Takes precedence over keep audio playing.",
)

/** Adds the strings above to res/values/strings.xml. Not selectable on its own. */
private val swipeSettingsStringsPatch = resourcePatch {
    finalize {
        val file = this["res/values/strings.xml"]
        val text = file.readText()
        val missing = SETTINGS_STRINGS.filter { (name, _) -> !text.contains("name=\"$name\"") }
        if (missing.isNotEmpty()) {
            val block = missing.entries.joinToString("\n") { (name, value) ->
                "    <string name=\"$name\">$value</string>"
            }
            val end = text.lastIndexOf("</resources>")
            check(end >= 0) { "Swipe Patches settings: res/values/strings.xml has no </resources>" }
            file.writeText(text.substring(0, end) + block + "\n" + text.substring(end))
        }
    }
}

@Suppress("unused")
val swipePatchesSettingsPatch = patch(
    name = "Swipe Patches settings",
    description = "Adds a \"Swipe Patches\" section to Piko's settings (Piko NewX) with a switch for each Swipe Patches feature: swipe to fullscreen, haptic feedback, ambient mode, follow device rotation and keep audio playing. Needs the Piko NewX settings patch in the same build.",
    default = true
) {
    compatibleWith(COMPATIBILITY_NEW_X)

    dependsOn(newXExtensionPatch, swipeSettingsStringsPatch)

    // finalize runs after every patch has executed, so Piko's settings classes are in the app by then
    // whatever order the patches are applied in.
    finalize {
        val registry = try {
            mutableClassDefBy(PIKO_SETTINGS_REGISTRY)
        } catch (e: Exception) {
            error("Swipe Patches settings needs Piko's NewX settings patch in the same build (SettingsRegistry was not found).")
        }
        val load = registry.methods.singleOrNull { method ->
            method.name == "load" && method.parameterTypes.isEmpty() && method.returnType == "V"
        } ?: error("Swipe Patches settings: SettingsRegistry.load() was not found")

        load.addInstructions(0, "invoke-static {}, $SETTINGS_CLASS->register()V")
    }
}
