/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * Settings entry points for mega features that previously had public helper
 * methods but no reachable UI caller (orders 741-749 in Settings > Advanced).
 * Never stores X session cookies or authentication tokens.
 */
public final class MegaLocalActions {
    private MegaLocalActions() {
    }

    private static int pad(Activity activity) {
        return (int) (16 * activity.getResources().getDisplayMetrics().density);
    }

    private static void showScrollDialog(Activity activity, String title, String body) {
        TextView text = new TextView(activity);
        text.setText(body == null || body.isEmpty() ? "(empty)" : body);
        text.setTextIsSelectable(true);
        int p = pad(activity);
        text.setPadding(p, p, p, p);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(text);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("OK", null)
                .show();
    }

    /** Order 741 (S): Clear the in-memory relay leak log. */
    public static final class ClearLeakLogAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            MegaPrivacy.clearLeakLog();
            Utils.showToastShort("Relay leak log cleared");
        }
    }

    /** Order 742 (P): Export sealed manifest encrypted with a receiver public key. */
    public static final class SealedManifestAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            if (MegaMedia.capturedCount() == 0) {
                Utils.showToastShort("No captured media yet. Enable harvest first.");
                return;
            }
            EditText input = new EditText(activity);
            input.setHint("Base64 receiver public key");
            new AlertDialog.Builder(activity)
                    .setTitle("Export sealed manifest (P)")
                    .setMessage("Enter the receiver Base64 public key to seal captured URLs.")
                    .setView(input)
                    .setPositiveButton("Export", (d, w) -> {
                        String pub = input.getText() == null ? "" : input.getText().toString().trim();
                        if (pub.isEmpty()) {
                            Utils.showToastShort("Public key is required");
                            return;
                        }
                        Thread t = new Thread(() -> {
                            try {
                                File out = MegaMedia.exportSealedManifest(pub);
                                activity.runOnUiThread(() -> Utils.showToastShort(
                                        out != null ? "Sealed manifest saved: " + out.getName()
                                                : "Sealed manifest export returned null"));
                            } catch (Throwable err) {
                                activity.runOnUiThread(() ->
                                        Utils.showToastShort("Export failed: " + err.getMessage()));
                            }
                        }, "piko-mega-sealed-export");
                        t.setDaemon(true);
                        t.start();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 743 (V): List encrypted local media vault items. */
    public static final class VaultListAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            List<String> items = MegaMedia.vaultList(activity);
            if (items == null || items.isEmpty()) {
                showScrollDialog(activity, "Media vault (V)", "Vault is empty.");
                return;
            }
            StringBuilder sb = new StringBuilder();
            for (String item : items) {
                sb.append("- ").append(item).append('\n');
            }
            showScrollDialog(activity, "Media vault (" + items.size() + ")", sb.toString().trim());
        }
    }

    /** Order 744 (X): Split text into a thread and optionally save as a local draft. */
    public static final class ThreadSplitterAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            int p = pad(activity);
            box.setPadding(p, p / 2, p, p / 2);

            EditText input = new EditText(activity);
            input.setHint("Paste long post text to split (280 chars/part)");
            input.setMinLines(4);
            try {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip()) {
                    ClipData clip = cm.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                        input.setText(clip.getItemAt(0).getText().toString());
                    }
                }
            } catch (Throwable ignored) { }
            box.addView(input);

            new AlertDialog.Builder(activity)
                    .setTitle("Thread splitter & drafts (X)")
                    .setView(box)
                    .setPositiveButton("Split", (d, w) -> {
                        String raw = input.getText() == null ? "" : input.getText().toString();
                        List<String> parts = MegaLocal.splitThread(raw, 280);
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < parts.size(); i++) {
                            sb.append('[').append(i + 1).append('/').append(parts.size()).append("] ")
                                    .append(parts.get(i)).append("\n\n");
                        }
                        showScrollDialog(activity, "Thread preview (" + parts.size() + " parts)",
                                sb.toString().trim());
                    })
                    .setNeutralButton("Save draft", (d, w) -> {
                        String raw = input.getText() == null ? "" : input.getText().toString().trim();
                        if (raw.isEmpty()) {
                            Utils.showToastShort("Text is empty");
                            return;
                        }
                        String id = MegaLocal.saveScheduledDraft(raw, System.currentTimeMillis());
                        Utils.showToastShort(id != null ? "Saved local draft: " + id : "Draft save failed");
                    })
                    .setNegativeButton("Drafts", (d, w) -> {
                        List<MegaLocal.ScheduledDraft> drafts = MegaLocal.listScheduledDrafts();
                        if (drafts == null || drafts.isEmpty()) {
                            showScrollDialog(activity, "Local drafts (X)", "No saved drafts.");
                            return;
                        }
                        StringBuilder sb = new StringBuilder();
                        for (MegaLocal.ScheduledDraft draft : drafts) {
                            String prev = draft.text == null ? "" : draft.text.replace('\n', ' ').trim();
                            if (prev.length() > 80) prev = prev.substring(0, 80) + "...";
                            sb.append("- ").append(draft.id).append(": ").append(prev).append('\n');
                        }
                        showScrollDialog(activity, "Local drafts (" + drafts.size() + ")", sb.toString().trim());
                    })
                    .show();
        }
    }

    /** Order 745 (Y): Manage regex timeline patterns and mute list. */
    public static final class RegexFilterManageAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            int p = pad(activity);
            box.setPadding(p, p / 2, p, p / 2);

            TextView regexLabel = new TextView(activity);
            regexLabel.setText("Regex patterns (one per line):");
            EditText regexInput = new EditText(activity);
            regexInput.setMinLines(3);
            regexInput.setText(MegaLocal.getRegexPatterns());

            TextView muteLabel = new TextView(activity);
            muteLabel.setText("Muted words/accounts (one per line):");
            EditText muteInput = new EditText(activity);
            muteInput.setMinLines(3);
            muteInput.setText(MegaLocal.getMuteList());

            box.addView(regexLabel);
            box.addView(regexInput);
            box.addView(muteLabel);
            box.addView(muteInput);

            new AlertDialog.Builder(activity)
                    .setTitle("Regex timeline filter (Y)")
                    .setView(box)
                    .setPositiveButton("Save", (d, w) -> {
                        MegaLocal.setRegexPatterns(regexInput.getText() == null ? "" : regexInput.getText().toString());
                        MegaLocal.setMuteList(muteInput.getText() == null ? "" : muteInput.getText().toString());
                        Utils.showToastShort("Filter rules saved");
                    })
                    .setNeutralButton("Clear", (d, w) -> {
                        MegaLocal.setRegexPatterns("");
                        MegaLocal.setMuteList("");
                        Utils.showToastShort("Filter rules cleared");
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 746 (AC): Password-encrypted local backup export. */
    public static final class BackupExportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            EditText pw = new EditText(activity);
            pw.setHint("Backup password");
            pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            new AlertDialog.Builder(activity)
                    .setTitle("Export encrypted backup (AC)")
                    .setMessage("Choose a password to encrypt local piko data (no X cookies stored).")
                    .setView(pw)
                    .setPositiveButton("Export", (d, w) -> {
                        String raw = pw.getText() == null ? "" : pw.getText().toString();
                        if (raw.length() < 6) {
                            Utils.showToastShort("Password must be at least 6 characters");
                            return;
                        }
                        char[] passChars = raw.toCharArray();
                        Thread t = new Thread(() -> {
                            try {
                                File out = MegaLocal.exportBackup(passChars);
                                activity.runOnUiThread(() -> Utils.showToastShort(
                                        out != null ? "Backup saved: " + out.getAbsolutePath()
                                                : "Backup export failed"));
                            } finally {
                                Arrays.fill(passChars, '\0');
                            }
                        }, "piko-mega-backup-export");
                        t.setDaemon(true);
                        t.start();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 747 (AC): Password-encrypted local backup import. */
    public static final class BackupImportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            int p = pad(activity);
            box.setPadding(p, p / 2, p, p / 2);

            EditText pathInput = new EditText(activity);
            pathInput.setHint("Full path to backup file");
            EditText pw = new EditText(activity);
            pw.setHint("Backup password");
            pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            box.addView(pathInput);
            box.addView(pw);

            new AlertDialog.Builder(activity)
                    .setTitle("Import encrypted backup (AC)")
                    .setView(box)
                    .setPositiveButton("Import", (d, w) -> {
                        String path = pathInput.getText() == null ? "" : pathInput.getText().toString().trim();
                        String raw = pw.getText() == null ? "" : pw.getText().toString();
                        if (path.isEmpty() || raw.isEmpty()) {
                            Utils.showToastShort("Path and password are required");
                            return;
                        }
                        File file = new File(path);
                        char[] passChars = raw.toCharArray();
                        Thread t = new Thread(() -> {
                            try {
                                boolean ok = MegaLocal.importBackup(file, passChars);
                                activity.runOnUiThread(() -> Utils.showToastShort(
                                        ok ? "Backup imported successfully" : "Backup import failed"));
                            } finally {
                                Arrays.fill(passChars, '\0');
                            }
                        }, "piko-mega-backup-import");
                        t.setDaemon(true);
                        t.start();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 749 (E): Cancel post(s) currently held by the undo delay. */
    public static final class CancelPendingPostAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            int cancelled = MegaLocal.cancelAllPendingPosts();
            Utils.showToastShort(cancelled > 0
                    ? "Post dibatalkan, tidak terkirim (" + cancelled + ")"
                    : "Tidak ada post yang sedang ditahan");
        }
    }

    /** Order 748 (T): Multi-account profile labels with Swiss city presets (no cookies stored). */
    public static final class AccountVaultManageAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            Set<String> cities = MegaLocal.swissCities();
            String cityHint = cities == null || cities.isEmpty() ? "Zurich" : String.join(", ", cities);

            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            int p = pad(activity);
            box.setPadding(p, p / 2, p, p / 2);

            EditText labelInput = new EditText(activity);
            labelInput.setHint("Profile label (e.g. main)");
            EditText cityInput = new EditText(activity);
            cityInput.setHint("Swiss city (" + cityHint + ")");
            box.addView(labelInput);
            box.addView(cityInput);

            new AlertDialog.Builder(activity)
                    .setTitle("Multi-account vault (T)")
                    .setMessage("Metadata labels only — X session cookies are never stored.")
                    .setView(box)
                    .setPositiveButton("Save", (d, w) -> {
                        String label = labelInput.getText() == null ? "" : labelInput.getText().toString().trim();
                        String city = cityInput.getText() == null ? "" : cityInput.getText().toString().trim();
                        if (label.isEmpty() || city.isEmpty()) {
                            Utils.showToastShort("Label and city are required");
                            return;
                        }
                        boolean ok = MegaLocal.saveAccountProfile(label, city);
                        Utils.showToastShort(ok ? "Saved profile: " + label : "Failed to save profile");
                    })
                    .setNeutralButton("List", (d, w) -> {
                        List<MegaLocal.AccountProfile> list = MegaLocal.listAccountProfiles();
                        if (list == null || list.isEmpty()) {
                            showScrollDialog(activity, "Account profiles (T)", "No saved profiles.");
                            return;
                        }
                        StringBuilder sb = new StringBuilder();
                        for (MegaLocal.AccountProfile ap : list) {
                            sb.append("- ").append(ap.label).append(" (").append(ap.city)
                                    .append(", ").append(ap.operator).append(")\n");
                        }
                        showScrollDialog(activity, "Account profiles (" + list.size() + ")",
                                sb.toString().trim());
                    })
                    .setNegativeButton("Delete", (d, w) -> {
                        String label = labelInput.getText() == null ? "" : labelInput.getText().toString().trim();
                        if (label.isEmpty()) {
                            Utils.showToastShort("Enter profile label to delete");
                            return;
                        }
                        boolean ok = MegaLocal.deleteAccountProfile(label);
                        Utils.showToastShort(ok ? "Deleted profile: " + label : "Profile not found");
                    })
                    .show();
        }
    }
}
