/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * Settings entry points for batch E (Advanced orders 871-891). Every
 * action is gated by its own default-OFF toggle directly above it in
 * Settings > Advanced, mirroring the AB pattern (orders 718/750-753).
 */
public final class MegaExtraActions {
    private MegaExtraActions() { }

    static final int PICK_BACKUP_REQUEST_CODE = 0x5073;

    static boolean requireEnabled(String settingId, String toggleName) {
        if (MegaExtra.enabled(settingId)) return true;
        Utils.showToastShort("Aktifkan dulu toggle \"" + toggleName + "\" di atas");
        return false;
    }

    static int pad(Activity activity) {
        return (int) (16 * activity.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Activity activity) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = pad(activity);
        box.setPadding(p, p / 2, p, p / 2);
        return box;
    }

    static EditText field(Activity activity, String hint, String initial, int minLines) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        if (initial != null) input.setText(initial);
        if (minLines > 1) input.setMinLines(minLines);
        return input;
    }

    static String textOf(EditText input) {
        return input.getText() == null ? "" : input.getText().toString();
    }

    static void showScrollDialog(Activity activity, String title, String body) {
        TextView text = new TextView(activity);
        text.setText(body == null || body.isEmpty() ? "(kosong)" : body);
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

    static String formatWhen(long whenMs) {
        if (whenMs <= 0L) return "tanpa jadwal";
        return new SimpleDateFormat("EEE dd MMM HH:mm", Locale.getDefault())
                .format(new Date(whenMs));
    }

    // ================= 871: ghost compose =================

    public static final class GhostComposeAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null
                    || !requireEnabled(MegaExtra.SETTING_GHOST, "Ghost compose lokal")) {
                return;
            }
            showGhostMenu(activity);
        }
    }

    private static void showGhostMenu(Activity activity) {
        List<MegaLocal.ScheduledDraft> drafts = MegaLocal.listScheduledDrafts();
        List<String> items = new ArrayList<>();
        items.add("+ Draft terjadwal baru");
        for (MegaLocal.ScheduledDraft draft : drafts) {
            String preview = draft.text == null ? "" : draft.text.replace('\n', ' ').trim();
            if (preview.length() > 48) preview = preview.substring(0, 48) + "…";
            items.add(formatWhen(draft.scheduledAtMs) + " — " + preview);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Ghost compose (" + drafts.size() + " draft)")
                .setMessage("Draft disimpan lokal. Saat waktunya tiba kamu dapat "
                        + "notifikasi; kirim tetap manual lewat composer.")
                .setItems(items.toArray(new String[0]), (dialog, which) -> {
                    if (which == 0) {
                        showGhostCreate(activity);
                    } else {
                        showGhostDraft(activity, drafts.get(which - 1));
                    }
                })
                .setNegativeButton("Tutup", null)
                .show();
    }

    private static void showGhostCreate(Activity activity) {
        LinearLayout box = column(activity);
        EditText text = field(activity, "Teks post", MegaExtra.clipboardText(activity), 4);
        EditText when = field(activity,
                "Kapan? 15m / 1h / 3h / 1d / HH:mm (mis. 19:30)", "1h", 1);
        box.addView(text);
        box.addView(when);
        new AlertDialog.Builder(activity)
                .setTitle("Draft terjadwal baru")
                .setView(box)
                .setPositiveButton("Simpan + alarm", (dialog, which) -> {
                    String body = textOf(text).trim();
                    long atMs = parseWhen(textOf(when).trim());
                    if (body.isEmpty()) {
                        Utils.showToastShort("Teks kosong");
                        return;
                    }
                    if (atMs <= System.currentTimeMillis()) {
                        Utils.showToastShort("Waktu tidak valid / sudah lewat");
                        return;
                    }
                    String id = MegaLocal.saveScheduledDraft(body, atMs);
                    if (id == null) {
                        Utils.showToastShort("Draft gagal disimpan (penyimpanan penuh?)");
                        return;
                    }
                    int scheduled = MegaExtra.scheduleGhostAlarms();
                    Utils.showToastShort("Draft disimpan, pengingat sekitar "
                            + formatWhen(atMs) + " (" + scheduled + " alarm aktif)");
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    /** 15m/1h/3h/1d relative, or HH:mm today/tomorrow. -1 when invalid. */
    static long parseWhen(String raw) {
        if (raw == null || raw.isEmpty()) return -1L;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        try {
            if (value.endsWith("m")) {
                return now + Long.parseLong(value.substring(0, value.length() - 1)) * 60_000L;
            }
            if (value.endsWith("h")) {
                return now + Long.parseLong(value.substring(0, value.length() - 1)) * 3_600_000L;
            }
            if (value.endsWith("d")) {
                return now + Long.parseLong(value.substring(0, value.length() - 1)) * 86_400_000L;
            }
            String[] parts = value.split(":");
            if (parts.length == 2) {
                int hour = Integer.parseInt(parts[0]);
                int minute = Integer.parseInt(parts[1]);
                if (hour < 0 || hour > 23 || minute < 0 || minute > 59) return -1L;
                Calendar calendar = Calendar.getInstance();
                calendar.set(Calendar.HOUR_OF_DAY, hour);
                calendar.set(Calendar.MINUTE, minute);
                calendar.set(Calendar.SECOND, 0);
                calendar.set(Calendar.MILLISECOND, 0);
                if (calendar.getTimeInMillis() <= now) {
                    calendar.add(Calendar.DAY_OF_YEAR, 1);
                }
                return calendar.getTimeInMillis();
            }
        } catch (NumberFormatException ignored) { }
        return -1L;
    }

    private static void showGhostDraft(Activity activity, MegaLocal.ScheduledDraft draft) {
        new AlertDialog.Builder(activity)
                .setTitle("Draft — " + formatWhen(draft.scheduledAtMs))
                .setMessage(draft.text)
                .setPositiveButton("Buka composer", (dialog, which) ->
                        MegaExtra.openComposer(activity, draft.text))
                .setNeutralButton("Salin", (dialog, which) -> {
                    MegaExtra.copyToClipboard(activity, draft.text);
                    Utils.showToastShort("Teks draft disalin");
                })
                .setNegativeButton("Hapus", (dialog, which) -> {
                    MegaLocal.deleteScheduledDraft(draft.id);
                    MegaExtra.cancelGhostNotification(draft.id);
                    Utils.showToastShort("Draft dihapus");
                })
                .show();
    }

    // ================= 873: composer templates =================

    public static final class ComposerTemplatesAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(
                    MegaExtra.SETTING_TEMPLATES, "Template composer + thread offline")) {
                return;
            }
            List<MegaExtra.Template> templates = MegaExtra.listTemplates();
            List<String> items = new ArrayList<>();
            items.add("+ Template baru");
            for (MegaExtra.Template template : templates) items.add(template.name);
            new AlertDialog.Builder(activity)
                    .setTitle("Template composer (" + templates.size() + ")")
                    .setMessage("Variabel: {date} {time} {day} {year} {clipboard} {counter}")
                    .setItems(items.toArray(new String[0]), (dialog, which) -> {
                        if (which == 0) {
                            showTemplateCreate(activity);
                        } else {
                            showTemplate(activity, templates.get(which - 1));
                        }
                    })
                    .setNegativeButton("Tutup", null)
                    .show();
        }
    }

    private static void showTemplateCreate(Activity activity) {
        LinearLayout box = column(activity);
        EditText name = field(activity, "Nama template", null, 1);
        EditText body = field(activity,
                "Isi, mis. Update {date} #{counter}: {clipboard}", null, 4);
        box.addView(name);
        box.addView(body);
        new AlertDialog.Builder(activity)
                .setTitle("Template baru")
                .setView(box)
                .setPositiveButton("Simpan", (dialog, which) -> {
                    boolean ok = MegaExtra.saveTemplate(textOf(name), textOf(body));
                    Utils.showToastShort(ok ? "Template disimpan" : "Template gagal disimpan");
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private static void showTemplate(Activity activity, MegaExtra.Template template) {
        String rendered = MegaExtra.renderTemplate(activity, template.body);
        new AlertDialog.Builder(activity)
                .setTitle(template.name)
                .setMessage(rendered)
                .setPositiveButton("Buka composer", (dialog, which) ->
                        MegaExtra.openComposer(activity, rendered))
                .setNeutralButton("Salin", (dialog, which) -> {
                    MegaExtra.copyToClipboard(activity, rendered);
                    Utils.showToastShort("Hasil template disalin");
                })
                .setNegativeButton("Hapus", (dialog, which) -> {
                    MegaExtra.deleteTemplate(template.name);
                    Utils.showToastShort("Template dihapus");
                })
                .show();
    }

    // ================= 874: offline thread queue =================

    public static final class ThreadQueueAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(
                    MegaExtra.SETTING_TEMPLATES, "Template composer + thread offline")) {
                return;
            }
            MegaExtra.ThreadQueue queue = MegaExtra.loadThreadQueue();
            if (queue == null || queue.current() == null) {
                showThreadQueueCreate(activity, queue);
                return;
            }
            String current = queue.current();
            new AlertDialog.Builder(activity)
                    .setTitle("Thread offline — bagian " + (queue.index + 1)
                            + "/" + queue.parts.size())
                    .setMessage(current)
                    .setPositiveButton("Buka composer", (dialog, which) ->
                            MegaExtra.openComposer(activity, current))
                    .setNeutralButton("Sudah kirim, lanjut", (dialog, which) -> {
                        MegaExtra.ThreadQueue next = MegaExtra.advanceThreadQueue();
                        if (next == null || next.current() == null) {
                            MegaExtra.clearThreadQueue();
                            Utils.showToastShort("Thread selesai, antrian dibersihkan");
                        } else {
                            run(activity);
                        }
                    })
                    .setNegativeButton("Antrian baru", (dialog, which) ->
                            showThreadQueueCreate(activity, queue))
                    .show();
        }
    }

    private static void showThreadQueueCreate(Activity activity, MegaExtra.ThreadQueue existing) {
        LinearLayout box = column(activity);
        EditText text = field(activity, "Teks panjang, dipecah 280 karakter/bagian",
                MegaExtra.clipboardText(activity), 6);
        box.addView(text);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("Antrian thread offline")
                .setMessage("Dipecah dan disimpan lokal. Kirim tiap bagian manual; "
                        + "tidak ada pengiriman otomatis.")
                .setView(box)
                .setPositiveButton("Pecah + simpan", (dialog, which) -> {
                    MegaExtra.ThreadQueue queue = MegaExtra.saveThreadQueue(textOf(text));
                    if (queue == null) {
                        Utils.showToastShort("Teks kosong");
                        return;
                    }
                    Utils.showToastShort("Antrian tersimpan: " + queue.parts.size() + " bagian");
                    new ThreadQueueAction().run(activity);
                })
                .setNegativeButton("Batal", null);
        if (existing != null) {
            builder.setNeutralButton("Hapus antrian", (dialog, which) -> {
                MegaExtra.clearThreadQueue();
                Utils.showToastShort("Antrian dihapus");
            });
        }
        builder.show();
    }

    // ================= 876: dedupe status =================

    public static final class DedupeStatusAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null
                    || !requireEnabled(MegaExtra.SETTING_DEDUPE, "Dedupe timeline lokal")) {
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Dedupe timeline")
                    .setMessage("Duplikat disembunyikan sejauh ini: "
                            + MegaExtra.prefLong("stats_hidden_duplicate", 0L)
                            + "\n\nDedupe bekerja per pemuatan timeline: post dengan id "
                            + "sama, atau penulis+teks sama (≥20 karakter), hanya tampil "
                            + "sekali. Refresh timeline untuk menerapkan.")
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Reset hitungan", (dialog, which) -> {
                        MegaExtra.putPrefLong("stats_hidden_duplicate", 0L);
                        Utils.showToastShort("Hitungan dedupe direset");
                    })
                    .show();
        }
    }

    // ================= 878: advanced filter manage =================

    public static final class AdvancedFilterAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(
                    MegaExtra.SETTING_ADV_FILTER, "Filter lanjutan (skor + mute sementara)")) {
                return;
            }
            String[] items = {
                    "Mute kata sementara", "Mute akun sementara",
                    "Daftar mute sementara", "Aturan skor + ambang", "Tes skor teks",
            };
            new AlertDialog.Builder(activity)
                    .setTitle("Filter lanjutan")
                    .setMessage("Regex/mute permanen tetap di \"Manage regex timeline "
                            + "filter\"; sekarang tersambung ke timeline. Di sini: mute "
                            + "berjangka + skor.")
                    .setItems(items, (dialog, which) -> {
                        switch (which) {
                            case 0 -> showExpiryMuteCreate(activity, "word");
                            case 1 -> showExpiryMuteCreate(activity, "account");
                            case 2 -> showExpiryMuteList(activity);
                            case 3 -> showScoreRules(activity);
                            case 4 -> showScoreTest(activity);
                            default -> { }
                        }
                    })
                    .setNegativeButton("Tutup", null)
                    .show();
        }
    }

    private static void showExpiryMuteCreate(Activity activity, String kind) {
        LinearLayout box = column(activity);
        EditText value = field(activity,
                "account".equals(kind) ? "Akun, mis. @contoh" : "Kata/frasa", null, 1);
        EditText hours = field(activity, "Durasi (jam)", "24", 1);
        hours.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(value);
        box.addView(hours);
        new AlertDialog.Builder(activity)
                .setTitle("account".equals(kind) ? "Mute akun sementara" : "Mute kata sementara")
                .setMessage("Hanya menyembunyikan lokal; tidak mengirim mute ke X.")
                .setView(box)
                .setPositiveButton("Simpan", (dialog, which) -> {
                    long durationHours;
                    try {
                        durationHours = Long.parseLong(textOf(hours).trim());
                    } catch (NumberFormatException ignored) {
                        durationHours = 0L;
                    }
                    boolean ok = durationHours > 0 && MegaExtra.addExpiryMute(
                            kind, textOf(value), durationHours * 3_600_000L);
                    Utils.showToastShort(ok
                            ? "Mute sementara aktif " + durationHours + " jam"
                            : "Input tidak valid");
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private static void showExpiryMuteList(Activity activity) {
        List<MegaExtra.ExpiryMute> mutes = MegaExtra.listExpiryMutes();
        if (mutes.isEmpty()) {
            showScrollDialog(activity, "Mute sementara", "Tidak ada mute sementara aktif.");
            return;
        }
        String[] items = new String[mutes.size()];
        for (int i = 0; i < mutes.size(); i++) {
            MegaExtra.ExpiryMute mute = mutes.get(i);
            items[i] = ("account".equals(mute.kind) ? "@" : "\"") + mute.value
                    + ("account".equals(mute.kind) ? "" : "\"")
                    + " — sampai " + formatWhen(mute.untilMs);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Mute sementara (" + mutes.size() + ") — ketuk untuk hapus")
                .setItems(items, (dialog, which) -> {
                    MegaExtra.ExpiryMute mute = mutes.get(which);
                    MegaExtra.removeExpiryMute(mute.kind, mute.value);
                    Utils.showToastShort("Mute dihapus: " + mute.value);
                })
                .setNegativeButton("Tutup", null)
                .show();
    }

    private static void showScoreRules(Activity activity) {
        LinearLayout box = column(activity);
        TextView label = new TextView(activity);
        label.setText("Satu aturan per baris: regex|skor (skor negatif = whitelist)");
        EditText rules = field(activity, "mis. giveaway|2\ncrypto|2\nresmi|-3",
                MegaExtra.getScoreRules(), 5);
        EditText threshold = field(activity, "Ambang sembunyi",
                String.valueOf(MegaExtra.getScoreThreshold()), 1);
        threshold.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(label);
        box.addView(rules);
        box.addView(threshold);
        new AlertDialog.Builder(activity)
                .setTitle("Aturan skor")
                .setView(box)
                .setPositiveButton("Simpan", (dialog, which) -> {
                    MegaExtra.setScoreRules(textOf(rules));
                    try {
                        MegaExtra.setScoreThreshold(
                                Integer.parseInt(textOf(threshold).trim()));
                    } catch (NumberFormatException ignored) { }
                    Utils.showToastShort("Aturan skor disimpan");
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private static void showScoreTest(Activity activity) {
        LinearLayout box = column(activity);
        EditText text = field(activity, "Teks contoh", MegaExtra.clipboardText(activity), 3);
        box.addView(text);
        new AlertDialog.Builder(activity)
                .setTitle("Tes skor")
                .setView(box)
                .setPositiveButton("Hitung", (dialog, which) -> {
                    int score = MegaExtra.scoreText(textOf(text));
                    int threshold = MegaExtra.getScoreThreshold();
                    showScrollDialog(activity, "Hasil tes skor",
                            "Skor: " + score + "\nAmbang: " + threshold
                                    + "\nKeputusan: " + (score >= threshold
                                            ? "DISEMBUNYIKAN" : "tampil"));
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    // ================= 880: download media per source =================

    public static final class ThreadMediaDownloadAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(MegaExtra.SETTING_THREAD_MEDIA,
                    "Download media thread/profil dari capture")) {
                return;
            }
            Map<String, List<String>> grouped = MegaExtra.capturedMediaBySource();
            if (grouped.isEmpty()) {
                Utils.showToastShort("Belum ada media tercapture. Aktifkan bulk "
                        + "download/harvest, buka thread/profilnya, lalu coba lagi.");
                return;
            }
            List<String> sources = new ArrayList<>(grouped.keySet());
            String[] items = new String[sources.size()];
            for (int i = 0; i < sources.size(); i++) {
                items[i] = MegaExtra.mediaSourceLabel(sources.get(i))
                        + " — " + grouped.get(sources.get(i)).size() + " media";
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Download media yang sudah dimuat")
                    .setMessage("Hanya media yang sudah tercapture dari layar yang "
                            + "pernah dibuka. Hasil + manifest di Downloads/piko-bulk.")
                    .setItems(items, (dialog, which) -> {
                        String source = sources.get(which);
                        List<String> urls = grouped.get(source);
                        String folder = "piko-" + (source.isEmpty()
                                ? "capture-lama"
                                : source.replaceAll("[^A-Za-z0-9._-]", "_"))
                                + "-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT)
                                        .format(new Date());
                        int queued = MegaMedia.downloadCapturedSubset(activity, urls, folder);
                        Utils.showToastShort("Mengunduh " + queued + " media ke "
                                + "Downloads/piko-bulk/" + folder);
                    })
                    .setNegativeButton("Tutup", null)
                    .show();
        }
    }

    // ================= 886: one-hand settings =================

    public static final class OneHandSettingsAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(
                    MegaExtra.SETTING_ONE_HAND, "Mode satu tangan (tombol melayang)")) {
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Mode satu tangan")
                    .setMessage("Tombol melayang muncul di layar X (bukan di atas "
                            + "aplikasi lain). Geser vertikal untuk pindah posisi, "
                            + "tahan untuk pindah sisi, ketuk untuk menu.\n\nSisi sekarang: "
                            + ("left".equals(MegaExtra.oneHandSide()) ? "kiri" : "kanan"))
                    .setPositiveButton("Pindah sisi", (dialog, which) ->
                            MegaExtra.toggleOneHandSide())
                    .setNeutralButton("Reset posisi", (dialog, which) -> {
                        MegaExtra.resetOneHandPosition();
                        Utils.showToastShort("Posisi tombol direset");
                    })
                    .setNegativeButton("Tutup", null)
                    .show();
        }
    }

    // ================= 888/889: full backup =================

    public static final class FullBackupExportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(
                    MegaExtra.SETTING_FULL_BACKUP, "Backup/restore semua setting lokal")) {
                return;
            }
            LinearLayout box = column(activity);
            EditText password = field(activity, "Password backup (min. 8 karakter)", null, 1);
            password.setInputType(
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            box.addView(password);
            new AlertDialog.Builder(activity)
                    .setTitle("Export backup penuh")
                    .setMessage("Semua setting piko + filter/mute/draft lokal, "
                            + "terenkripsi password. Tanpa cookie/token/capture media.")
                    .setView(box)
                    .setPositiveButton("Export", (dialog, which) -> {
                        char[] chars = textOf(password).toCharArray();
                        if (chars.length < 8) {
                            Utils.showToastShort("Password minimal 8 karakter");
                            Arrays.fill(chars, '\0');
                            return;
                        }
                        Thread thread = new Thread(() -> {
                            try {
                                File out = MegaExtra.exportFullBackup(chars);
                                activity.runOnUiThread(() -> Utils.showToastShort(
                                        out != null
                                                ? "Backup tersimpan: " + out.getAbsolutePath()
                                                : "Backup gagal"));
                            } finally {
                                Arrays.fill(chars, '\0');
                            }
                        }, "piko-mega-extra-backup-export");
                        thread.setDaemon(true);
                        thread.start();
                    })
                    .setNegativeButton("Batal", null)
                    .show();
        }
    }

    public static final class FullBackupImportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !requireEnabled(
                    MegaExtra.SETTING_FULL_BACKUP, "Backup/restore semua setting lokal")) {
                return;
            }
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            activity.startActivityForResult(intent, PICK_BACKUP_REQUEST_CODE);
        }
    }

    /** Routed from NewXSettingsActivity.onUnhandledActivityResult. */
    public static boolean handleActivityResult(
            Activity activity, int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != PICK_BACKUP_REQUEST_CODE) return false;
        if (resultCode != Activity.RESULT_OK) return true;
        Uri uri = data == null ? null : data.getData();
        if (uri == null) {
            Utils.showToastShort("Tidak ada file dipilih");
            return true;
        }
        LinearLayout box = column(activity);
        EditText password = field(activity, "Password backup", null, 1);
        password.setInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(password);
        new AlertDialog.Builder(activity)
                .setTitle("Import backup penuh")
                .setMessage("Setting dan data lokal saat ini akan ditimpa isi backup.")
                .setView(box)
                .setPositiveButton("Import", (dialog, which) -> {
                    char[] chars = textOf(password).toCharArray();
                    Thread thread = new Thread(() -> {
                        String summary = null;
                        try {
                            byte[] raw = readAll(activity, uri, 10L * 1024L * 1024L);
                            if (raw != null) {
                                summary = MegaExtra.importFullBackup(raw, chars);
                            }
                        } catch (Throwable ignored) { }
                        Arrays.fill(chars, '\0');
                        String result = summary;
                        activity.runOnUiThread(() -> {
                            if (result == null) {
                                Utils.showToastShort(
                                        "Import gagal (password salah / file bukan backup piko)");
                            } else {
                                showScrollDialog(activity, "Backup dipulihkan",
                                        result + "\n\nRestart aplikasi agar semua "
                                                + "toggle terbaca ulang.");
                            }
                        });
                    }, "piko-mega-extra-backup-import");
                    thread.setDaemon(true);
                    thread.start();
                })
                .setNegativeButton("Batal", null)
                .show();
        return true;
    }

    static byte[] readAll(Activity activity, Uri uri, long maxBytes) throws Exception {
        try (InputStream input = activity.getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int read;
            long total = 0L;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) return null;
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    // ================= 891: local stats =================

    public static final class LocalStatsAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null
                    || !requireEnabled(MegaExtra.SETTING_STATS, "Statistik lokal")) {
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Statistik lokal")
                    .setMessage(MegaExtra.statsReport())
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Reset", (dialog, which) -> {
                        MegaExtra.resetStats();
                        Utils.showToastShort("Statistik direset");
                    })
                    .show();
        }
    }
}
