package app.morphe.extension.newx.settings;

import android.content.Intent;

import androidx.annotation.Nullable;

import app.morphe.extension.crimera.settings.PikoSettingsActivity;
import app.morphe.extension.newx.featureswitches.FeatureSwitchImportExport;
import app.morphe.extension.newx.mega.MegaBatchMl;
import app.morphe.extension.newx.mega.MegaExtraActions;
import app.morphe.extension.newx.mega.MegaExtraMediaActions;
import app.morphe.extension.newx.mega.MegaOcr;
import app.morphe.extension.newx.misc.UpdateFont;

/**
 * The activity the patch declares in the manifest. Layout, navigation and theming live in the shared
 * {@link PikoSettingsActivity}; NewX supplies its configuration through {@link NewXSettingsHost} and
 * only handles the results of the NewX features launched from its screens.
 */
public final class NewXSettingsActivity extends PikoSettingsActivity {
    @Override
    protected void onUnhandledActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (FeatureSwitchImportExport.handleActivityResult(this, requestCode, resultCode, data)) {
            return;
        }
        if (UpdateFont.handleActivityResult(this, requestCode, resultCode, data)) {
            return;
        }
        if (MegaBatchMl.handleActivityResult(this, requestCode, resultCode, data)) {
            return;
        }
        if (MegaExtraActions.handleActivityResult(this, requestCode, resultCode, data)) {
            return;
        }
        if (MegaExtraMediaActions.handleActivityResult(this, requestCode, resultCode, data)) {
            return;
        }
        MegaOcr.handleActivityResult(this, requestCode, resultCode, data);
    }
}
