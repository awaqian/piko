/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.ScrollView;
import android.widget.TextView;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import java.util.List;

import app.morphe.extension.crimera.settings.SettingsActionHandler;

/**
 * Settings entry points for mega reports that previously had no UI caller:
 * the relay leak log (S) and the local visibility report (Z). Registered as
 * Advanced actions right after the captured-media actions (order 733/734).
 */
public final class MegaReportActions {
    private MegaReportActions() {
    }

    private static void showReport(Activity activity, String title, String body) {
        if (activity == null) return;
        TextView text = new TextView(activity);
        text.setText(body == null || body.isEmpty() ? "(empty)" : body);
        text.setTextIsSelectable(true);
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(text);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("OK", null)
                .show();
    }

    /** "Show relay leak log" — direct X hosts blocked by the kill-switch. */
    public static final class LeakReportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            showReport(activity, "Relay leak log", MegaPrivacy.leakReport());
        }
    }

    /**
     * "Copy captured media links" (catalog copy-media-link, toggle 766):
     * copies the direct media URLs captured by the harvest/bulk capture
     * (toggles 702/719) to the clipboard, one per line.
     */
    public static final class CopyMediaLinksAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            if (!MegaFeatures.enabled("newx.advanced.mega_catalog_copy_media_link", false)) {
                Toast.makeText(activity,
                        "Enable the copy media link toggle (766) first",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            List<String> urls = MegaMedia.capturedUrls();
            if (urls == null || urls.isEmpty()) {
                Toast.makeText(activity,
                        "No captured media yet: enable group media harvest or bulk download, then browse",
                        Toast.LENGTH_LONG).show();
                return;
            }
            ClipboardManager clipboard = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(
                        "media links", String.join("\n", urls)));
            }
            Toast.makeText(activity, urls.size() + " media link(s) copied",
                    Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * "Performance diagnostics" (RE 12.53): opens X's own hidden
     * PerfDiagnosticsActivity inside the app. Own-device data only.
     */
    public static final class PerfDiagnosticsAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            try {
                Intent intent = new Intent();
                intent.setClassName(activity.getPackageName(),
                        "com.x.perfdiagnostics.ui.PerfDiagnosticsActivity");
                activity.startActivity(intent);
            } catch (RuntimeException exception) {
                Toast.makeText(activity,
                        "PerfDiagnosticsActivity not available in this X build",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** "Show visibility report" — locally recorded own-post impressions. */
    public static final class VisibilityReportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            showReport(activity, "Visibility report", MegaLocal.visibilityReport());
        }
    }
}
