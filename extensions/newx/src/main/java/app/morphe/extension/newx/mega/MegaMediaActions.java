/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * Settings entry points for captured group-chat / bulk media. Registered as
 * Advanced actions right after the mega toggles (order 731/732) by the mega
 * feature pack patch, so the harvest feature is reachable from the UI
 * instead of existing only as uncalled extension methods.
 */
public final class MegaMediaActions {
    private MegaMediaActions() {
    }

    /** "Download all captured media" — queues every captured URL. */
    public static final class DownloadAllCapturedAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            int captured = MegaMedia.capturedCount();
            if (captured == 0) {
                Utils.showToastShort("No captured media yet. Enable group chat media "
                        + "harvest, open the group chat, then try again.");
                return;
            }
            int queued = MegaMedia.downloadAllCaptured(activity);
            Utils.showToastShort("Downloading " + queued
                    + " captured media to Downloads/piko-bulk");
        }
    }

    /** "Export captured media manifest" — writes manifest.txt/.json only. */
    public static final class ExportManifestAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            int captured = MegaMedia.capturedCount();
            if (captured == 0) {
                Utils.showToastShort("No captured media yet. Enable group chat media "
                        + "harvest, open the group chat, then try again.");
                return;
            }
            Thread exporter = new Thread(() -> {
                int exported = MegaMedia.exportManifest(activity);
                activity.runOnUiThread(() -> Utils.showToastShort(exported >= 0
                        ? "Manifest for " + exported
                                + " captured media saved to Downloads/piko-bulk"
                        : "Manifest export failed: no writable Downloads folder"));
            }, "piko-mega-manifest-export");
            exporter.setDaemon(true);
            exporter.start();
        }
    }
}
