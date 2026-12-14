package app.crimera.patches.newx.premium

import app.crimera.patches.common.requireAtMostOne
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAllOrNull
import app.crimera.patches.newx.models.fieldForToStringLabel
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.methodCall
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

// Shared URT/Compose timeline media-action handler.
internal object NewXDownloadEventHandlerFingerprint : Fingerprint(
    definingClass = "Lcom/x/urt/items/post/",
    filters = listOf(string("download_video_to_offline")),
)

/**
 * Video-tab click handler that runs the media download/save path.
 *
 * Up to 12.50 the event dispatcher and the download itself were one method taking the
 * video-tab event. In 12.51.0-prod.01 they are split: the dispatcher
 * (`Lcom/x/video/tab/r0;->l(Lcom/x/video/tab/ba;)V`, holding the
 * `download_video_to_offline`/`download_video` scribe strings) forwards the ordinary
 * download to `Lcom/x/video/tab/r0;->h(Lcom/x/models/media/t3;Lcom/x/models/r1;)V`
 * (media, post), and only that extracted method still carries the subscription check,
 * the downloadable check and the watermarked-download flag, in this order. Both shapes
 * are therefore matched, with the parameter count as the only difference.
 */
internal object NewXVideoTabDownloadHandlerFingerprint : Fingerprint(
    definingClass = "Lcom/x/video/tab/",
    filters = listOf(
        // Subscription check.
        methodCall(definingClass = "Lcom/x/subscriptions/", returnType = "Z"),
        // Media downloadable check.
        methodCall(definingClass = "Lcom/x/models/", parameters = emptyList(), returnType = "Z"),
        string("subscriptions_watermarked_video_download_enabled"),
    ),
    parameters = listOf("L"),
    returnType = "V",
)

/** 12.51 split shape of [NewXVideoTabDownloadHandlerFingerprint]: (media, post) parameters. */
internal object NewXVideoTabDownloadHandlerSplitFingerprint : Fingerprint(
    definingClass = "Lcom/x/video/tab/",
    filters = listOf(
        // Subscription check.
        methodCall(definingClass = "Lcom/x/subscriptions/", returnType = "Z"),
        // Media downloadable check.
        methodCall(definingClass = "Lcom/x/models/", parameters = emptyList(), returnType = "Z"),
        string("subscriptions_watermarked_video_download_enabled"),
    ),
    parameters = listOf("L", "L"),
    returnType = "V",
)

/** The single video-tab download handler, in whichever of the two shapes this build uses. */
internal fun resolveNewXVideoTabDownloadHandler(): Match =
    requireExactlyOne(
        "NewX video-tab download handler",
        listOf(
            NewXVideoTabDownloadHandlerFingerprint,
            NewXVideoTabDownloadHandlerSplitFingerprint,
        ).flatMap { fingerprint -> fingerprint.scopedMatchAllOrNull().orEmpty() }
            .distinctBy { match -> match.originalMethod.toString() },
    )

// All-tier premium gate used by media saving.
internal object SubscriptionsFeaturesHasAnyPremiumFingerprint : Fingerprint(
    definingClass = "Lcom/x/subscriptions/",
    returnType = "Z",
    strings =
        listOf(
            "feature/premium_basic",
            "feature/premium_plus",
            "feature/twitter_blue_verified",
        ),
)

/** Two-tier premium gate used by offline-video and media-gallery downloads. */
internal object SubscriptionsFeaturesOfflinePremiumFingerprint : Fingerprint(
    definingClass = "Lcom/x/subscriptions/",
    returnType = "Z",
    parameters = emptyList(),
    filters =
        listOf(
            string("feature/twitter_blue_verified"),
            string("feature/premium_plus"),
        ),
    custom = { method, _ ->
        method.implementation?.instructions?.none { instruction ->
            instruction.getReference<StringReference>()?.string == "feature/premium_basic"
        } == true
    },
)

// Global feature flag used by every offline-video surface.
internal object SubscriptionsFeaturesOfflineVideoEnabledFingerprint : Fingerprint(
    definingClass = "Lcom/x/subscriptions/",
    returnType = "Z",
    parameters = emptyList(),
    filters = listOf(string("subscriptions_feature_offline_video")),
)

private const val DOWNLOADABLE_TEXT = ", isDownloadable="

/**
 * The downloadable field of a media-content model class, derived from its `toString()`
 * label. Needed when a build has no downloadable accessor method to match at all (see
 * [MediaContentImageClassFingerprint]): the field is then forced at construction instead.
 */
internal fun mediaContentDownloadableField(classDef: ClassDef): FieldReference =
    downloadableField(classDef)

// The model accessor is obfuscated, so derive its field from the semantic toString label. The
// shared resolver handles both direct and helper-based StringBuilder layouts.
private fun downloadableField(classDef: ClassDef): FieldReference {
    val toStringMethods =
        classDef.methods.filter { method ->
            method.name == "toString" &&
                method.parameterTypes.isEmpty() &&
                method.returnType == "Ljava/lang/String;"
        }
    if (toStringMethods.size != 1) {
        throw PatchException(
            "Expected exactly one NewX media-content toString() while resolving '$DOWNLOADABLE_TEXT' " +
                "in ${classDef.type}, found ${toStringMethods.size}: " +
                toStringMethods.joinToString { it.toString() }.ifEmpty { "<none>" },
        )
    }

    val field = toStringMethods.single().fieldForToStringLabel(DOWNLOADABLE_TEXT)
    if (field.definingClass != classDef.type || field.type != "Z") {
        throw PatchException(
            "NewX '$DOWNLOADABLE_TEXT' resolved to an unexpected field in ${classDef.type}; " +
                "expected local boolean, found $field",
        )
    }
    return field
}

private fun Method.booleanFieldsRead(): List<FieldReference> =
    implementation?.instructions
        ?.filter { instruction -> instruction.opcode == Opcode.IGET_BOOLEAN }
        ?.mapNotNull { instruction -> instruction.getReference<FieldReference>() }
        ?.distinctBy(FieldReference::toString)
        .orEmpty()

private fun Method.writesField(field: FieldReference): Boolean =
    implementation?.instructions?.any { instruction ->
        instruction.opcode == Opcode.IPUT_BOOLEAN &&
            instruction.getReference<FieldReference>()?.toString() == field.toString()
    } == true

private fun ClassDef.hasNamedDownloadableAccessor(): Boolean =
    methods.any { method ->
        method.name == "isDownloadable" &&
            method.parameterTypes.isEmpty() &&
            method.returnType == "Z"
    }

/**
 * The obfuscated downloadable property is the only no-argument boolean method reading the field
 * rendered next to `isDownloadable=`; component methods are excluded from the structural match.
 */
private fun isLegacyDownloadableAccessor(
    method: Method,
    classDef: ClassDef,
): Boolean {
    if (!AccessFlags.FINAL.isSet(method.accessFlags)) return false
    // A preserved semantic accessor is already the preferred shape. Do not reinterpret a
    // generated component reader as a second legacy accessor in that shape.
    if (classDef.hasNamedDownloadableAccessor()) return false
    val methodFields = method.booleanFieldsRead()
    if (methodFields.size != 1) return false

    val field = downloadableField(classDef)
    if (methodFields.single().toString() != field.toString()) return false

    val accessors =
        classDef.methods.filter { candidate ->
            candidate.returnType == "Z" &&
                candidate.parameterTypes.isEmpty() &&
                requireAtMostOne(
                    label = "boolean fields read by NewX legacy downloadable accessor $candidate",
                    candidates = candidate.booleanFieldsRead(),
                )?.toString() == field.toString()
        }
    if (accessors.size != 1) {
        throw PatchException(
            "Expected exactly one NewX legacy downloadable accessor for $field in ${classDef.type}, " +
                "found ${accessors.size}: " +
                accessors.joinToString { it.toString() }.ifEmpty { "<none>" },
        )
    }

    val constructors = classDef.methods.filter { it.name == "<init>" }
    if (constructors.none { it.writesField(field) }) {
        throw PatchException(
            "NewX legacy downloadable field $field is not initialized by any constructor in ${classDef.type}; " +
                "constructors: " +
                constructors.joinToString { it.toString() }.ifEmpty { "<none>" },
        )
    }
    return accessors.single().toString() == method.toString()
}

internal object MediaContentVideoClassFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/",
    name = "toString",
    filters = listOf(string("MediaContentVideo(mediaId=")),
)

// Resolve either a preserved property name or the structural obfuscated accessor.
internal object MediaContentVideoIsDownloadableFingerprint : Fingerprint(
    classFingerprint = MediaContentVideoClassFingerprint,
    returnType = "Z",
    parameters = emptyList(),
    custom = { method, classDef ->
        method.name == "isDownloadable" || isLegacyDownloadableAccessor(method, classDef)
    },
)

internal object MediaContentGifClassFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/",
    name = "toString",
    filters = listOf(string("MediaContentGif(mediaId=")),
)

// Resolve either a preserved property name or the structural obfuscated accessor.
internal object MediaContentGifIsDownloadableFingerprint : Fingerprint(
    classFingerprint = MediaContentGifClassFingerprint,
    returnType = "Z",
    parameters = emptyList(),
    custom = { method, classDef ->
        method.name == "isDownloadable" || isLegacyDownloadableAccessor(method, classDef)
    },
)

/**
 * In 12.51.0-prod.01 the image model (`Lcom/x/models/u4;`) has no downloadable accessor
 * at all: unlike the video (`Lcom/x/models/x4;->h()Z`) and GIF (`Lcom/x/models/r4;->h()Z`)
 * models, which implement the `Lcom/x/models/media/t3;->h()Z` interface method, it
 * implements no interface and declares no no-argument boolean method, and every reader
 * reads the public final field rendered as `isDownloadable=` in `toString()` directly.
 * The accessor fingerprint below therefore matches nothing on that build, and the
 * patch falls back to this class fingerprint plus forcing the field's constructor
 * writes. Older builds keep the accessor shape, which is tried first.
 */
internal object MediaContentImageClassFingerprint : Fingerprint(
    definingClass = "Lcom/x/models/",
    name = "toString",
    filters = listOf(string("MediaContentImage(mediaId=")),
)

// Resolve either a preserved property name or the structural obfuscated accessor. Absent
// entirely on 12.51 (see above); the class fingerprint is the fallback there.
internal object MediaContentImageIsDownloadableFingerprint : Fingerprint(
    classFingerprint = MediaContentImageClassFingerprint,
    returnType = "Z",
    parameters = emptyList(),
    custom = { method, classDef ->
        method.name == "isDownloadable" || isLegacyDownloadableAccessor(method, classDef)
    },
)
