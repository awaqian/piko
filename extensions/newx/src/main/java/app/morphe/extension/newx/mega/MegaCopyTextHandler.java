package app.morphe.extension.newx.mega;

import android.content.Context;

import java.util.List;

import app.morphe.extension.newx.misc.NewXPostOptionActions;
import app.morphe.extension.newx.misc.NewXPostOptions;
import app.morphe.extension.newx.settings.NewXLogger;
import app.morphe.extension.newx.translation.PostTranslator;
import app.morphe.extension.newx.utils.NewXUtils;
import app.morphe.extension.shared.Utils;

/**
 * Mega H: "Copy post text" post-menu option. Registered from MegaPatch via
 * {@code newXPostOption(...)} (same contribution mechanism as Translator /
 * Crash logs); the option only appears while {@code mega_copy_text} is ON.
 * The post text is read through a patch-time bridge onto the timeline post
 * model (patched by MegaPatch, independent of the Translator patch), then
 * refined to the visible text (note body / display range / display URLs)
 * when the Translator bridges are also patched, and copied via
 * {@link MegaLocal#copyText(Context, String)}.
 */
public final class MegaCopyTextHandler {
    private static final String OPTION_NAME = NewXPostOptionActions.COPY_TEXT_ACTION;
    private static final String OPTION_LABEL = "Copy post text";
    private static final String URT_POST_CLASS = "com.x.models.timelines.items.UrtTimelinePost";

    private MegaCopyTextHandler() {
    }

    public static List<?> addOption(List<?> groups) {
        return NewXPostOptions.addOption(groups, OPTION_NAME, MegaLocal.isCopyTextEnabled());
    }

    public static String labelFor(Object action, Object originalLabel) {
        if (isCopyTextAction(action)) return OPTION_LABEL;
        return originalLabel instanceof String ? (String) originalLabel : null;
    }

    public static boolean usesIcon(Object action) {
        return isCopyTextAction(action);
    }

    public static boolean handleOptionAction(Object presenter, Object action) {
        if (!isCopyTextAction(action)) return false;

        try {
            NewXUtils.PresenterData presenterData =
                    NewXUtils.findPresenterData(presenter, URT_POST_CLASS);
            Context context = presenterData.getContext();
            Object post = presenterData.getValue();
            if (post == null) {
                Utils.showToastShort("Could not find the selected post");
                return true;
            }

            String text = PostTranslator.visiblePostText(post, readPostTextOrNull(post));
            if (text == null || text.trim().isEmpty()) {
                Utils.showToastShort("This post has no text to copy");
                return true;
            }
            // copyText re-checks the toggle, writes the clipboard and toasts.
            MegaLocal.copyText(context, text.trim());
            return true;
        } catch (IllegalAccessException | RuntimeException exception) {
            NewXLogger.printException(() -> "Failed to copy NewX post text", exception);
            Utils.showToastShort("Could not copy this post");
            return true;
        }
    }

    private static boolean isCopyTextAction(Object action) {
        return NewXPostOptions.isAction(action, OPTION_NAME);
    }

    private static String readPostTextOrNull(Object post) {
        try {
            return readPostText(post);
        } catch (ClassCastException exception) {
            return null;
        }
    }

    // Replaced at patch time by MegaPatch with a typed read of the timeline
    // post's text getter (same model resolution as the Translator bridge).
    private static String readPostText(Object post) {
        throw new IllegalStateException("Unpatched Mega copy-text bridge");
    }
}
