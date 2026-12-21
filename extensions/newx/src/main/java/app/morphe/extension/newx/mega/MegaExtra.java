/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.crimera.settings.StringSetSetting;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.BooleanSetting;
import app.morphe.extension.shared.settings.Setting;
import app.morphe.extension.shared.settings.StringSetting;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Batch E candidate features (Advanced orders 870-891), all local and
 * default OFF. Nothing here sends posts automatically, stores session
 * tokens, or talks to a server of ours: ghost compose only reminds and
 * opens a prefilled composer for the user to send manually, because no
 * composer hook is proven safe for unattended sending (the undo-delay
 * interceptor can hold a request X itself created; crafting our own
 * create-post request would mean handling auth, which is out of scope).
 */
public final class MegaExtra {
    private MegaExtra() { }

    public static final String SETTING_GHOST = "newx.advanced.mega_extra_ghost_compose";
    public static final String SETTING_TEMPLATES = "newx.advanced.mega_extra_composer_templates";
    public static final String SETTING_DEDUPE = "newx.advanced.mega_extra_timeline_dedupe";
    public static final String SETTING_ADV_FILTER = "newx.advanced.mega_extra_advanced_filter";
    public static final String SETTING_THREAD_MEDIA = "newx.advanced.mega_extra_thread_media_download";
    public static final String SETTING_OCR_TRANSLATE = "newx.advanced.mega_extra_ocr_translate";
    public static final String SETTING_FACE_EXIF = "newx.advanced.mega_extra_face_blur_exif";
    public static final String SETTING_ONE_HAND = "newx.advanced.mega_extra_one_hand_floating";
    public static final String SETTING_FULL_BACKUP = "newx.advanced.mega_extra_full_backup";
    public static final String SETTING_STATS = "newx.advanced.mega_extra_local_stats";

    private static final String PREFS_NAME = "mega_extra";
    private static final Object LOCK = new Object();
    private static boolean initialized;
    private static long sessionStartedAtMs;

    public static boolean enabled(String settingId) {
        try {
            return SettingsRegistry.getBooleanOrDefault(settingId, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static SharedPreferences prefs() {
        try {
            Context context = Utils.getContext();
            if (context == null) return null;
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String prefString(String key, String fallback) {
        try {
            SharedPreferences prefs = prefs();
            if (prefs == null) return fallback;
            String value = prefs.getString(key, fallback);
            return value == null ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    static void putPrefString(String key, String value) {
        try {
            SharedPreferences prefs = prefs();
            if (prefs != null) prefs.edit().putString(key, value).apply();
        } catch (Throwable ignored) { }
    }

    static long prefLong(String key, long fallback) {
        try {
            SharedPreferences prefs = prefs();
            return prefs == null ? fallback : prefs.getLong(key, fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    static void putPrefLong(String key, long value) {
        try {
            SharedPreferences prefs = prefs();
            if (prefs != null) prefs.edit().putLong(key, value).apply();
        } catch (Throwable ignored) { }
    }

    public static void init() {
        synchronized (LOCK) {
            if (initialized) return;
            initialized = true;
            sessionStartedAtMs = System.currentTimeMillis();
        }
        try {
            // Session counters restart at 0 per process; carry totals over.
            putPrefLong("stats_requests_base", prefLong("stats_requests_total", 0L));
            putPrefLong("stats_bytes_up_base", prefLong("stats_bytes_up_total", 0L));
            putPrefLong("stats_bytes_down_base", prefLong("stats_bytes_down_total", 0L));
        } catch (Throwable ignored) { }
        try {
            registerOneHandLifecycle();
        } catch (Throwable ignored) { }
        try {
            if (enabled(SETTING_GHOST)) {
                scheduleGhostAlarms();
                notifyDueGhostDrafts();
            }
        } catch (Throwable ignored) { }
    }

    // ================= ghost compose (870/871) =================
    // Drafts live in MegaLocal's existing scheduled-draft store. This layer
    // adds the alarm + notification; sending stays manual (see class note).

    public static final String EXTRA_GHOST_DRAFT_ID = "mega_extra_ghost_draft_id";
    public static final String GHOST_ACTION_COPY = "copy";
    public static final String GHOST_ACTION_DELETE = "delete";
    private static final String KEY_GHOST_NOTIFIED = "ghost_notified_ids";
    private static final String GHOST_CHANNEL = "piko_mega_extra_ghost";

    /** (Re)schedule an inexact alarm for every future ghost draft. */
    public static int scheduleGhostAlarms() {
        Context context = Utils.getContext();
        if (context == null) return 0;
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null) return 0;
        int scheduled = 0;
        long now = System.currentTimeMillis();
        for (MegaLocal.ScheduledDraft draft : MegaLocal.listScheduledDrafts()) {
            if (draft.scheduledAtMs <= now) continue;
            try {
                // Inexact on purpose: setExact* needs SCHEDULE_EXACT_ALARM on
                // Android 12+, which X may not hold. The reminder can land a
                // few minutes late; the UI says "sekitar".
                alarms.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, draft.scheduledAtMs,
                        ghostPendingIntent(context, draft.id, null));
                scheduled++;
            } catch (Throwable ignored) { }
        }
        return scheduled;
    }

    static PendingIntent ghostPendingIntent(Context context, String draftId, String action) {
        Intent intent = new Intent(context, MegaExtraReceiver.class);
        intent.putExtra(EXTRA_GHOST_DRAFT_ID, draftId);
        if (action != null) intent.putExtra("mega_extra_ghost_action", action);
        int requestCode = (draftId + "|" + action).hashCode();
        return PendingIntent.getBroadcast(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Notify once per draft whose time passed while the app was closed. */
    public static void notifyDueGhostDrafts() {
        if (!enabled(SETTING_GHOST)) return;
        long now = System.currentTimeMillis();
        Set<String> notified = ghostNotifiedIds();
        boolean changed = false;
        for (MegaLocal.ScheduledDraft draft : MegaLocal.listScheduledDrafts()) {
            if (draft.scheduledAtMs > now || notified.contains(draft.id)) continue;
            showGhostNotification(draft);
            notified.add(draft.id);
            changed = true;
        }
        if (changed) {
            JSONArray array = new JSONArray();
            for (String id : notified) array.put(id);
            putPrefString(KEY_GHOST_NOTIFIED, array.toString());
        }
    }

    private static Set<String> ghostNotifiedIds() {
        Set<String> ids = new LinkedHashSet<>();
        try {
            JSONArray array = new JSONArray(prefString(KEY_GHOST_NOTIFIED, "[]"));
            for (int i = 0; i < array.length(); i++) {
                String id = array.optString(i, "");
                if (!id.isEmpty()) ids.add(id);
            }
        } catch (Throwable ignored) { }
        return ids;
    }

    static void markGhostNotified(String draftId) {
        Set<String> notified = ghostNotifiedIds();
        if (notified.add(draftId)) {
            JSONArray array = new JSONArray();
            for (String id : notified) array.put(id);
            putPrefString(KEY_GHOST_NOTIFIED, array.toString());
        }
    }

    public static MegaLocal.ScheduledDraft ghostDraftById(String id) {
        if (id == null) return null;
        for (MegaLocal.ScheduledDraft draft : MegaLocal.listScheduledDrafts()) {
            if (id.equals(draft.id)) return draft;
        }
        return null;
    }

    public static void showGhostNotification(MegaLocal.ScheduledDraft draft) {
        try {
            Context context = Utils.getContext();
            if (context == null || draft == null) return;
            NotificationManager manager =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(new NotificationChannel(
                        GHOST_CHANNEL, "Ghost compose (piko)",
                        NotificationManager.IMPORTANCE_DEFAULT));
            }
            String preview = draft.text == null ? "" : draft.text.trim();
            if (preview.length() > 140) preview = preview.substring(0, 140) + "…";
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(context, GHOST_CHANNEL)
                    : new Notification.Builder(context);
            builder.setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle("Draft siap kirim (ghost compose)")
                    .setContentText(preview)
                    .setStyle(new Notification.BigTextStyle().bigText(preview))
                    .setAutoCancel(true)
                    .setContentIntent(composerPendingIntent(context, draft.text))
                    .addAction(new Notification.Action.Builder(
                            null, "Salin teks",
                            ghostPendingIntent(context, draft.id, GHOST_ACTION_COPY)).build())
                    .addAction(new Notification.Action.Builder(
                            null, "Hapus draft",
                            ghostPendingIntent(context, draft.id, GHOST_ACTION_DELETE)).build());
            manager.notify(ghostNotificationId(draft.id), builder.build());
        } catch (Throwable ignored) { }
    }

    static int ghostNotificationId(String draftId) {
        return 0x6E0000 + Math.abs(draftId == null ? 0 : draftId.hashCode() % 10000);
    }

    static void cancelGhostNotification(String draftId) {
        try {
            Context context = Utils.getContext();
            if (context == null) return;
            NotificationManager manager =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.cancel(ghostNotificationId(draftId));
        } catch (Throwable ignored) { }
    }

    /**
     * Prefilled composer via X's own share target (ACTION_SEND text/plain
     * pinned to this package). The user still presses Post themselves.
     */
    public static Intent composerIntent(Context context, String text) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
        if (context != null) intent.setPackage(context.getPackageName());
        return intent;
    }

    private static PendingIntent composerPendingIntent(Context context, String text) {
        Intent intent = composerIntent(context, text);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(
                context, ("composer|" + text).hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    public static boolean openComposer(Activity activity, String text) {
        try {
            activity.startActivity(composerIntent(activity, text));
            return true;
        } catch (Throwable ignored) {
            copyToClipboard(activity, text);
            Utils.showToastShort("Composer tidak terbuka; teks disalin ke clipboard");
            return false;
        }
    }

    public static void copyToClipboard(Context context, String text) {
        try {
            Context ctx = context != null ? context : Utils.getContext();
            if (ctx == null) return;
            ClipboardManager clipboard =
                    (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("piko", text == null ? "" : text));
            }
        } catch (Throwable ignored) { }
    }

    static String clipboardText(Context context) {
        try {
            ClipboardManager clipboard =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) return "";
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return "";
            CharSequence text = clip.getItemAt(0).getText();
            return text == null ? "" : text.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    // ================= composer templates + offline thread queue (872-874) =================

    private static final String KEY_TEMPLATES = "composer_templates_json";
    private static final String KEY_TEMPLATE_COUNTER = "composer_template_counter";
    private static final String KEY_THREAD_QUEUE = "thread_queue_json";
    private static final int MAX_TEMPLATES = 50;

    public static final class Template {
        public final String name;
        public final String body;

        Template(String name, String body) {
            this.name = name;
            this.body = body;
        }
    }

    public static List<Template> listTemplates() {
        List<Template> templates = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefString(KEY_TEMPLATES, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String name = item.optString("name", "").trim();
                String body = item.optString("body", "");
                if (!name.isEmpty() && !body.isEmpty()) templates.add(new Template(name, body));
            }
        } catch (Throwable ignored) { }
        return templates;
    }

    public static boolean saveTemplate(String name, String body) {
        if (name == null || body == null) return false;
        String cleanName = name.trim();
        if (cleanName.isEmpty() || body.trim().isEmpty()) return false;
        List<Template> templates = listTemplates();
        templates.removeIf(t -> t.name.equalsIgnoreCase(cleanName));
        if (templates.size() >= MAX_TEMPLATES) return false;
        templates.add(new Template(cleanName, body));
        return persistTemplates(templates);
    }

    public static boolean deleteTemplate(String name) {
        List<Template> templates = listTemplates();
        boolean removed = templates.removeIf(t -> t.name.equalsIgnoreCase(name));
        return removed && persistTemplates(templates);
    }

    private static boolean persistTemplates(List<Template> templates) {
        try {
            JSONArray array = new JSONArray();
            for (Template template : templates) {
                JSONObject item = new JSONObject();
                item.put("name", template.name);
                item.put("body", template.body);
                array.put(item);
            }
            putPrefString(KEY_TEMPLATES, array.toString());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Variables: {date} {time} {day} {year} {clipboard} {counter}.
     * {counter} increments once per render so numbered posts stay in order.
     */
    public static String renderTemplate(Context context, String body) {
        if (body == null) return "";
        Date now = new Date();
        String rendered = body
                .replace("{date}", new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(now))
                .replace("{time}", new SimpleDateFormat("HH:mm", Locale.ROOT).format(now))
                .replace("{day}", new SimpleDateFormat("EEEE", Locale.getDefault()).format(now))
                .replace("{year}", new SimpleDateFormat("yyyy", Locale.ROOT).format(now));
        if (rendered.contains("{clipboard}")) {
            rendered = rendered.replace("{clipboard}", clipboardText(context));
        }
        if (rendered.contains("{counter}")) {
            long counter = prefLong(KEY_TEMPLATE_COUNTER, 0L) + 1L;
            putPrefLong(KEY_TEMPLATE_COUNTER, counter);
            rendered = rendered.replace("{counter}", String.valueOf(counter));
        }
        return rendered;
    }

    /** Offline thread queue: split once, then step part by part manually. */
    public static final class ThreadQueue {
        public final List<String> parts;
        public final int index;

        ThreadQueue(List<String> parts, int index) {
            this.parts = parts;
            this.index = index;
        }

        public String current() {
            return index >= 0 && index < parts.size() ? parts.get(index) : null;
        }
    }

    public static ThreadQueue saveThreadQueue(String text) {
        List<String> parts = MegaLocal.splitThread(text == null ? "" : text, 280);
        if (parts.isEmpty()) return null;
        persistThreadQueue(parts, 0);
        return new ThreadQueue(parts, 0);
    }

    public static ThreadQueue loadThreadQueue() {
        try {
            JSONObject root = new JSONObject(prefString(KEY_THREAD_QUEUE, "{}"));
            JSONArray array = root.optJSONArray("parts");
            if (array == null || array.length() == 0) return null;
            List<String> parts = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                String part = array.optString(i, "");
                if (!part.isEmpty()) parts.add(part);
            }
            if (parts.isEmpty()) return null;
            int index = Math.max(0, Math.min(root.optInt("index", 0), parts.size()));
            return new ThreadQueue(parts, index);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static ThreadQueue advanceThreadQueue() {
        ThreadQueue queue = loadThreadQueue();
        if (queue == null) return null;
        int next = Math.min(queue.index + 1, queue.parts.size());
        persistThreadQueue(queue.parts, next);
        return new ThreadQueue(queue.parts, next);
    }

    public static void clearThreadQueue() {
        putPrefString(KEY_THREAD_QUEUE, "{}");
    }

    private static void persistThreadQueue(List<String> parts, int index) {
        try {
            JSONObject root = new JSONObject();
            JSONArray array = new JSONArray();
            for (String part : parts) array.put(part);
            root.put("parts", array);
            root.put("index", index);
            root.put("created_at", System.currentTimeMillis());
            putPrefString(KEY_THREAD_QUEUE, root.toString());
        } catch (Throwable ignored) { }
    }

    // ================= timeline dedupe + advanced filter + stats counting =================
    // One pass state per thread: X re-emits the accumulated timeline on every
    // page, so dedupe must be scoped to a single filter pass, never persisted
    // as "already shown" (that would hide the whole timeline on re-emit).

    private static final class TimelinePass {
        final boolean dedupe;
        final boolean advancedFilter;
        final boolean regexFilter;
        final boolean stats;
        final Set<String> seenIds = new HashSet<>();
        final Set<String> seenHashes = new HashSet<>();
        int newPostsSeen;
        int hiddenDuplicate;
        int hiddenFilter;

        TimelinePass(boolean dedupe, boolean advancedFilter, boolean regexFilter, boolean stats) {
            this.dedupe = dedupe;
            this.advancedFilter = advancedFilter;
            this.regexFilter = regexFilter;
            this.stats = stats;
        }
    }

    private static final ThreadLocal<TimelinePass> CURRENT_PASS = new ThreadLocal<>();

    /**
     * Starts a mega timeline pass when any batch-E timeline feature (or the
     * existing regex filter, which previously had no timeline caller) is on.
     * Returns true when a pass is active and must be ended by the caller.
     */
    public static boolean beginTimelinePass() {
        try {
            boolean dedupe = enabled(SETTING_DEDUPE);
            boolean advanced = enabled(SETTING_ADV_FILTER);
            boolean regex = MegaLocal.isRegexFilterEnabled();
            boolean stats = enabled(SETTING_STATS);
            if (!dedupe && !advanced && !regex && !stats) return false;
            CURRENT_PASS.set(new TimelinePass(dedupe, advanced, regex, stats));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean timelinePassActive() {
        return CURRENT_PASS.get() != null;
    }

    public static void endTimelinePass() {
        TimelinePass pass = CURRENT_PASS.get();
        CURRENT_PASS.remove();
        if (pass == null) return;
        try {
            if (pass.stats && pass.newPostsSeen > 0) {
                addStat("stats_posts_seen", pass.newPostsSeen);
            }
            if (pass.hiddenDuplicate > 0) addStat("stats_hidden_duplicate", pass.hiddenDuplicate);
            if (pass.hiddenFilter > 0) addStat("stats_hidden_filter", pass.hiddenFilter);
            persistStatsSeenIds();
            touchScrollTime();
        } catch (Throwable ignored) { }
    }

    /**
     * Per-post decision inside a pass. True = hide this post locally.
     * Order: stats counting, dedupe (same id, then same author+text hash),
     * existing regex/mute filter, advanced expiry mutes + score rules.
     */
    public static boolean checkPost(String postId, String text, String author) {
        TimelinePass pass = CURRENT_PASS.get();
        if (pass == null) return false;
        try {
            String id = postId == null ? "" : postId.trim();
            if (pass.stats && !id.isEmpty() && statsSeenIds().add(id)) {
                pass.newPostsSeen++;
                statsSeenDirty = true;
            }
            if (pass.dedupe) {
                if (!id.isEmpty() && !pass.seenIds.add(id)) {
                    pass.hiddenDuplicate++;
                    return true;
                }
                String hash = contentHash(text, author);
                if (hash != null && !pass.seenHashes.add(hash)) {
                    pass.hiddenDuplicate++;
                    return true;
                }
            }
            if (pass.regexFilter && MegaLocal.shouldHide(text, author)) {
                pass.hiddenFilter++;
                return true;
            }
            if (pass.advancedFilter && advancedShouldHide(text, author)) {
                pass.hiddenFilter++;
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Same-content key; short texts are exempt so "lol" replies survive. */
    static String contentHash(String text, String author) {
        if (text == null) return null;
        String normalized = text.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (normalized.length() < 20) return null;
        String handle = author == null ? "" : author.trim().toLowerCase(Locale.ROOT);
        if (handle.startsWith("@")) handle = handle.substring(1);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((handle + "\n" + normalized).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 12; i++) {
                hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
            }
            return hex.toString();
        } catch (Throwable ignored) {
            return handle + "|" + normalized.hashCode();
        }
    }

    // ---- advanced filter: expiry mutes + scored rules ----

    private static final String KEY_EXPIRY_MUTES = "advanced_expiry_mutes_json";
    private static final String KEY_SCORE_RULES = "advanced_score_rules";
    private static final String KEY_SCORE_THRESHOLD = "advanced_score_threshold";
    private static List<ExpiryMute> expiryMuteCache;
    private static long expiryMuteCacheAtMs;
    private static List<Pattern> scorePatterns;
    private static List<Integer> scoreValues;
    private static String scoreSource;

    public static final class ExpiryMute {
        public final String kind; // "word" or "account"
        public final String value;
        public final long untilMs;

        ExpiryMute(String kind, String value, long untilMs) {
            this.kind = kind;
            this.value = value;
            this.untilMs = untilMs;
        }
    }

    public static List<ExpiryMute> listExpiryMutes() {
        // Called per timeline post: serve a short-lived cache, but never
        // past the nearest expiry so mutes still lift on time.
        synchronized (LOCK) {
            if (expiryMuteCache != null
                    && System.currentTimeMillis() - expiryMuteCacheAtMs < 15_000L) {
                long nowMs = System.currentTimeMillis();
                boolean anyExpired = false;
                for (ExpiryMute mute : expiryMuteCache) {
                    if (mute.untilMs <= nowMs) { anyExpired = true; break; }
                }
                if (!anyExpired) return expiryMuteCache;
            }
        }
        List<ExpiryMute> mutes = new ArrayList<>();
        long now = System.currentTimeMillis();
        try {
            JSONArray array = new JSONArray(prefString(KEY_EXPIRY_MUTES, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                long until = item.optLong("until", 0L);
                if (until <= now) continue; // expired mutes drop themselves
                String kind = item.optString("kind", "word");
                String value = item.optString("value", "").trim();
                if (!value.isEmpty()) mutes.add(new ExpiryMute(kind, value, until));
            }
        } catch (Throwable ignored) { }
        synchronized (LOCK) {
            expiryMuteCache = mutes;
            expiryMuteCacheAtMs = System.currentTimeMillis();
        }
        return mutes;
    }

    public static boolean addExpiryMute(String kind, String value, long durationMs) {
        if (value == null || value.trim().isEmpty() || durationMs <= 0) return false;
        String cleanKind = "account".equals(kind) ? "account" : "word";
        String cleanValue = value.trim().toLowerCase(Locale.ROOT);
        if (cleanKind.equals("account") && cleanValue.startsWith("@")) {
            cleanValue = cleanValue.substring(1);
        }
        List<ExpiryMute> mutes = listExpiryMutes();
        String finalValue = cleanValue;
        mutes.removeIf(m -> m.kind.equals(cleanKind) && m.value.equals(finalValue));
        mutes.add(new ExpiryMute(cleanKind, cleanValue, System.currentTimeMillis() + durationMs));
        return persistExpiryMutes(mutes);
    }

    public static boolean removeExpiryMute(String kind, String value) {
        List<ExpiryMute> mutes = listExpiryMutes();
        boolean removed = mutes.removeIf(
                m -> m.kind.equals(kind) && m.value.equalsIgnoreCase(value));
        return removed && persistExpiryMutes(mutes);
    }

    private static boolean persistExpiryMutes(List<ExpiryMute> mutes) {
        synchronized (LOCK) {
            expiryMuteCache = null;
        }
        try {
            JSONArray array = new JSONArray();
            for (ExpiryMute mute : mutes) {
                JSONObject item = new JSONObject();
                item.put("kind", mute.kind);
                item.put("value", mute.value);
                item.put("until", mute.untilMs);
                array.put(item);
            }
            putPrefString(KEY_EXPIRY_MUTES, array.toString());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Score rules, one per line: regex|score (score may be negative). */
    public static String getScoreRules() {
        return prefString(KEY_SCORE_RULES, "");
    }

    public static void setScoreRules(String rules) {
        putPrefString(KEY_SCORE_RULES, rules == null ? "" : rules);
        synchronized (LOCK) {
            scorePatterns = null;
            scoreValues = null;
            scoreSource = null;
        }
    }

    public static int getScoreThreshold() {
        return (int) prefLong(KEY_SCORE_THRESHOLD, 3L);
    }

    public static void setScoreThreshold(int threshold) {
        putPrefLong(KEY_SCORE_THRESHOLD, Math.max(1, Math.min(100, threshold)));
    }

    private static void compileScoreRules() {
        String source = getScoreRules();
        synchronized (LOCK) {
            if (scorePatterns != null && source.equals(scoreSource)) return;
            List<Pattern> patterns = new ArrayList<>();
            List<Integer> values = new ArrayList<>();
            for (String rawLine : source.split("\\R")) {
                String line = rawLine.trim();
                if (line.isEmpty()) continue;
                int bar = line.lastIndexOf('|');
                if (bar <= 0 || bar == line.length() - 1) continue;
                int value;
                try {
                    value = Integer.parseInt(line.substring(bar + 1).trim());
                } catch (NumberFormatException ignored) {
                    continue;
                }
                try {
                    patterns.add(Pattern.compile(
                            line.substring(0, bar).trim(),
                            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
                    values.add(value);
                } catch (PatternSyntaxException ignored) {
                    // Invalid user regex: skip, never crash the timeline.
                }
            }
            scorePatterns = patterns;
            scoreValues = values;
            scoreSource = source;
        }
    }

    /** Total score of a text under the user's rules; exposed for the test UI. */
    public static int scoreText(String text) {
        if (text == null || text.isEmpty()) return 0;
        compileScoreRules();
        String sample = text.length() > 4000 ? text.substring(0, 4000) : text;
        int total = 0;
        List<Pattern> patterns;
        List<Integer> values;
        synchronized (LOCK) {
            patterns = scorePatterns;
            values = scoreValues;
        }
        if (patterns == null) return 0;
        for (int i = 0; i < patterns.size(); i++) {
            try {
                if (patterns.get(i).matcher(sample).find()) total += values.get(i);
            } catch (Throwable ignored) { }
        }
        return total;
    }

    static boolean advancedShouldHide(String text, String author) {
        String handle = author == null ? "" : author.trim().toLowerCase(Locale.ROOT);
        if (handle.startsWith("@")) handle = handle.substring(1);
        String lowerText = text == null ? "" : text.toLowerCase(Locale.ROOT);
        for (ExpiryMute mute : listExpiryMutes()) {
            if (mute.kind.equals("account")) {
                if (!handle.isEmpty() && handle.equals(mute.value)) return true;
            } else if (!lowerText.isEmpty() && lowerText.contains(mute.value)) {
                return true;
            }
        }
        return scoreText(text) >= getScoreThreshold();
    }

    // ================= local stats (890/891) =================
    // Counters only: posts seen (unique ids), hidden counts, foreground
    // scroll time approximated from timeline passes, and session quota from
    // interceptor byte counts. No URLs, hosts, or post content are stored.

    private static final String KEY_STATS_SEEN_IDS = "stats_seen_post_ids";
    private static final int MAX_STATS_SEEN = 5000;
    private static LinkedHashSet<String> statsSeenCache;
    private static boolean statsSeenDirty;
    private static long lastScrollTouchMs;

    private static synchronized LinkedHashSet<String> statsSeenIds() {
        if (statsSeenCache == null) {
            statsSeenCache = new LinkedHashSet<>();
            try {
                JSONArray array = new JSONArray(prefString(KEY_STATS_SEEN_IDS, "[]"));
                for (int i = 0; i < array.length(); i++) {
                    String id = array.optString(i, "");
                    if (!id.isEmpty()) statsSeenCache.add(id);
                }
            } catch (Throwable ignored) { }
        }
        return statsSeenCache;
    }

    private static synchronized void persistStatsSeenIds() {
        if (!statsSeenDirty || statsSeenCache == null) return;
        statsSeenDirty = false;
        while (statsSeenCache.size() > MAX_STATS_SEEN) {
            Iterator<String> iterator = statsSeenCache.iterator();
            iterator.next();
            iterator.remove();
        }
        JSONArray array = new JSONArray();
        for (String id : statsSeenCache) array.put(id);
        putPrefString(KEY_STATS_SEEN_IDS, array.toString());
    }

    public static void clearStatsSeenIds() {
        synchronized (MegaExtra.class) {
            statsSeenIds().clear();
            statsSeenDirty = true;
        }
        persistStatsSeenIds();
    }

    private static void addStat(String key, long delta) {
        putPrefLong(key, prefLong(key, 0L) + delta);
    }

    /** Foreground time between timeline passes, capped per gap. */
    private static void touchScrollTime() {
        long now = System.currentTimeMillis();
        if (lastScrollTouchMs > 0L) {
            long gap = now - lastScrollTouchMs;
            if (gap > 0L && gap <= 5L * 60L * 1000L) {
                addStat("stats_scroll_ms", gap);
            }
        }
        lastScrollTouchMs = now;
    }

    private static final AtomicLong SESSION_REQUESTS = new AtomicLong();
    private static final AtomicLong SESSION_BYTES_UP = new AtomicLong();
    private static final AtomicLong SESSION_BYTES_DOWN = new AtomicLong();
    private static volatile long lastStatsPersistMs;

    /**
     * Byte/request counter. Reads only Content-Length metadata, never peeks
     * bodies, so it costs no quota and cannot break traffic. Installed
     * before the relay interceptor like the other mega interceptors.
     */
    public static final Interceptor INTERCEPTOR = chain -> {
        Request request = chain.request();
        if (!enabled(SETTING_STATS)) {
            return chain.proceed(request);
        }
        try {
            SESSION_REQUESTS.incrementAndGet();
            if (request.body() != null) {
                long length = request.body().contentLength();
                if (length > 0) SESSION_BYTES_UP.addAndGet(length);
            }
        } catch (Throwable ignored) { }
        Response response = chain.proceed(request);
        try {
            if (response.body() != null) {
                long length = response.body().contentLength();
                if (length > 0) SESSION_BYTES_DOWN.addAndGet(length);
            }
            long now = System.currentTimeMillis();
            if (now - lastStatsPersistMs > 30_000L) {
                lastStatsPersistMs = now;
                persistSessionStats();
            }
        } catch (Throwable ignored) { }
        return response;
    };

    private static void persistSessionStats() {
        putPrefLong("stats_requests_total",
                prefLong("stats_requests_base", 0L) + SESSION_REQUESTS.get());
        putPrefLong("stats_bytes_up_total",
                prefLong("stats_bytes_up_base", 0L) + SESSION_BYTES_UP.get());
        putPrefLong("stats_bytes_down_total",
                prefLong("stats_bytes_down_base", 0L) + SESSION_BYTES_DOWN.get());
    }

    public static String statsReport() {
        persistSessionStats();
        long sessionMs = sessionStartedAtMs > 0L
                ? System.currentTimeMillis() - sessionStartedAtMs : 0L;
        StringBuilder sb = new StringBuilder();
        sb.append("Statistik lokal piko (hanya di HP ini)\n\n");
        sb.append("Post unik terlihat: ").append(prefLong("stats_posts_seen", 0L)).append('\n');
        sb.append("Duplikat disembunyikan: ").append(prefLong("stats_hidden_duplicate", 0L)).append('\n');
        sb.append("Disembunyikan filter: ").append(prefLong("stats_hidden_filter", 0L)).append('\n');
        sb.append("Waktu scroll (perkiraan): ")
                .append(formatDuration(prefLong("stats_scroll_ms", 0L))).append('\n');
        sb.append("Sesi ini: ").append(formatDuration(sessionMs)).append('\n');
        sb.append("Request sesi ini: ").append(SESSION_REQUESTS.get()).append('\n');
        sb.append("Kuota sesi ini (Content-Length): naik ")
                .append(formatBytes(SESSION_BYTES_UP.get()))
                .append(", turun ").append(formatBytes(SESSION_BYTES_DOWN.get())).append('\n');
        sb.append("Total tercatat: ").append(prefLong("stats_requests_total", 0L))
                .append(" request, naik ").append(formatBytes(prefLong("stats_bytes_up_total", 0L)))
                .append(", turun ").append(formatBytes(prefLong("stats_bytes_down_total", 0L)))
                .append("\n\nCatatan: byte dihitung dari header Content-Length; "
                + "respons chunked/streaming tidak terhitung penuh.");
        return sb.toString();
    }

    public static void resetStats() {
        SESSION_REQUESTS.set(0L);
        SESSION_BYTES_UP.set(0L);
        SESSION_BYTES_DOWN.set(0L);
        String[] keys = {
                "stats_posts_seen", "stats_hidden_duplicate", "stats_hidden_filter",
                "stats_scroll_ms", "stats_requests_total", "stats_bytes_up_total",
                "stats_bytes_down_total", "stats_requests_base", "stats_bytes_up_base",
                "stats_bytes_down_base",
        };
        for (String key : keys) putPrefLong(key, 0L);
        clearStatsSeenIds();
    }

    static String formatDuration(long ms) {
        long seconds = Math.max(0L, ms / 1000L);
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        long rest = seconds % 60L;
        if (hours > 0) return hours + " jam " + minutes + " mnt";
        if (minutes > 0) return minutes + " mnt " + rest + " dtk";
        return rest + " dtk";
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    // ================= captured media grouped by source (879/880) =================

    /** Friendly label for a captured-media source operation name. */
    public static String mediaSourceLabel(String source) {
        if (source == null || source.isEmpty()) return "Capture lama (tanpa sumber)";
        String lower = source.toLowerCase(Locale.ROOT);
        if (lower.contains("tweetdetail")) return "Thread (" + source + ")";
        if (lower.contains("usertweets") || lower.contains("usermedia")
                || lower.contains("user")) return "Profil (" + source + ")";
        if (lower.contains("hometimeline") || lower.contains("home")) {
            return "Timeline (" + source + ")";
        }
        if (lower.contains("bookmark")) return "Bookmark (" + source + ")";
        if (lower.contains("search")) return "Pencarian (" + source + ")";
        if (lower.contains("dm") || lower.contains("chat") || lower.contains("conversation")) {
            return "DM/chat (" + source + ")";
        }
        return source;
    }

    /** Source -> URLs, newest groups first by latest capture time. */
    public static Map<String, List<String>> capturedMediaBySource() {
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        Map<String, Long> latest = new LinkedHashMap<>();
        for (JSONObject entry : MegaMedia.capturedEntries()) {
            String url = entry.optString("url", "");
            if (url.isEmpty()) continue;
            String source = entry.optString("source", "");
            grouped.computeIfAbsent(source, k -> new ArrayList<>()).add(url);
            latest.merge(source, entry.optLong("captured_at", 0L), Math::max);
        }
        List<String> sources = new ArrayList<>(grouped.keySet());
        sources.sort((a, b) -> Long.compare(
                latest.getOrDefault(b, 0L), latest.getOrDefault(a, 0L)));
        Map<String, List<String>> ordered = new LinkedHashMap<>();
        for (String source : sources) ordered.put(source, grouped.get(source));
        return ordered;
    }

    // ================= full local backup (887-889) =================
    // Extends the AC backup: every catalog setting (boolean/string/string
    // set), the post-filter rules, and the mega_local + mega_extra
    // preference stores. Excluded on purpose: captured media URLs, the
    // keystore-encrypted account vault blob (useless without this device's
    // key), and anything credential-shaped. Same PBKDF2 + AES-GCM envelope
    // family as MegaLocal.exportBackup, with its own magic.

    private static final int BACKUP_PBKDF2_ITERATIONS = 120_000;
    private static final long MAX_BACKUP_BYTES = 10L * 1024L * 1024L;
    private static final Set<String> BACKUP_PREF_EXCLUDES = new HashSet<>(List.of(
            "mega_vault_blob", "mega_analytics", KEY_STATS_SEEN_IDS));

    public static File exportFullBackup(char[] password) {
        try {
            if (password == null || password.length < 8) return null;
            Context context = Utils.getContext();
            if (context == null) return null;

            JSONObject plain = new JSONObject();
            plain.put("version", 2);
            plain.put("exported_at", System.currentTimeMillis());
            plain.put("settings_all", collectCatalogSettings());
            JSONObject known = new JSONObject();
            known.put("post_filtering_enabled",
                    new BooleanSetting("newx.content.post_filtering.enabled", true).get());
            known.put("post_filtering_rules",
                    new StringSetting("newx.content.post_filtering.rules", "").get());
            plain.put("known_settings", known);
            JSONObject prefsDump = new JSONObject();
            prefsDump.put("mega_local", dumpPrefs(
                    context.getSharedPreferences("mega_local", Context.MODE_PRIVATE)));
            prefsDump.put(PREFS_NAME, dumpPrefs(prefs()));
            plain.put("prefs", prefsDump);

            SecureRandom random = new SecureRandom();
            byte[] salt = new byte[16];
            byte[] iv = new byte[12];
            random.nextBytes(salt);
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, deriveBackupKey(password, salt),
                    new GCMParameterSpec(128, iv));
            byte[] ciphertext = cipher.doFinal(
                    plain.toString().getBytes(StandardCharsets.UTF_8));

            JSONObject envelope = new JSONObject();
            envelope.put("magic", "mega-extra-full-backup");
            envelope.put("version", 2);
            envelope.put("kdf", "PBKDF2WithHmacSHA256");
            envelope.put("iterations", BACKUP_PBKDF2_ITERATIONS);
            envelope.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
            envelope.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
            envelope.put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP));

            String name = "piko-full-backup-"
                    + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date())
                    + ".json";
            File folder = backupFolder(context);
            if (folder == null) return null;
            File file = new File(folder, name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
            }
            return file;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static File backupFolder(Context context) {
        try {
            File downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            File folder = downloads != null ? new File(downloads, "piko-backup") : null;
            if (folder != null && (folder.isDirectory() || folder.mkdirs())) return folder;
        } catch (Throwable ignored) { }
        try {
            File external = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (external != null) {
                File folder = new File(external, "piko-backup");
                if (folder.isDirectory() || folder.mkdirs()) return folder;
            }
        } catch (Throwable ignored) { }
        return context.getFilesDir();
    }

    /** Walks the settings catalog reflectively (id + children fields). */
    private static JSONObject collectCatalogSettings() throws Exception {
        JSONObject settings = new JSONObject();
        Set<String> ids = new LinkedHashSet<>();
        try {
            collectCatalogIds(SettingsRegistry.catalog(), ids, 0);
        } catch (Throwable ignored) { }
        for (String id : ids) {
            try {
                Setting<?> setting = SettingsRegistry.settingOrNull(id);
                if (setting == null) continue;
                JSONObject entry = new JSONObject();
                if (setting instanceof BooleanSetting booleanSetting) {
                    entry.put("t", "b");
                    entry.put("v", Boolean.TRUE.equals(booleanSetting.get()));
                } else if (setting instanceof StringSetSetting stringSetSetting) {
                    entry.put("t", "ss");
                    JSONArray array = new JSONArray();
                    Set<String> values = stringSetSetting.get();
                    if (values != null) {
                        for (String value : values) array.put(value);
                    }
                    entry.put("v", array);
                } else if (setting instanceof StringSetting stringSetting) {
                    entry.put("t", "s");
                    String value = stringSetting.get();
                    entry.put("v", value == null ? "" : value);
                } else {
                    continue;
                }
                settings.put(id, entry);
            } catch (Throwable ignored) { }
        }
        return settings;
    }

    private static void collectCatalogIds(Object node, Set<String> ids, int depth) {
        if (node == null || depth > 8) return;
        if (node instanceof Iterable<?> iterable) {
            for (Object child : iterable) collectCatalogIds(child, ids, depth + 1);
            return;
        }
        try {
            Field idField = findField(node.getClass(), "id");
            if (idField != null && idField.getType() == String.class) {
                idField.setAccessible(true);
                Object id = idField.get(node);
                if (id instanceof String string && !string.isEmpty()) ids.add(string);
            }
        } catch (Throwable ignored) { }
        try {
            Field childrenField = findField(node.getClass(), "children");
            if (childrenField != null) {
                childrenField.setAccessible(true);
                collectCatalogIds(childrenField.get(node), ids, depth + 1);
            }
        } catch (Throwable ignored) { }
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    private static JSONObject dumpPrefs(SharedPreferences prefs) throws Exception {
        JSONObject dump = new JSONObject();
        if (prefs == null) return dump;
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (BACKUP_PREF_EXCLUDES.contains(entry.getKey())) continue;
            Object value = entry.getValue();
            JSONObject item = new JSONObject();
            if (value instanceof String string) {
                item.put("t", "s");
                item.put("v", string);
            } else if (value instanceof Boolean bool) {
                item.put("t", "b");
                item.put("v", bool);
            } else if (value instanceof Long longValue) {
                item.put("t", "l");
                item.put("v", longValue);
            } else if (value instanceof Integer intValue) {
                item.put("t", "i");
                item.put("v", intValue);
            } else if (value instanceof Float floatValue) {
                item.put("t", "f");
                item.put("v", floatValue.doubleValue());
            } else if (value instanceof Set<?> set) {
                item.put("t", "ss");
                JSONArray array = new JSONArray();
                for (Object element : set) array.put(String.valueOf(element));
                item.put("v", array);
            } else {
                continue;
            }
            dump.put(entry.getKey(), item);
        }
        return dump;
    }

    /** Returns a human summary, or null when the backup cannot be restored. */
    public static String importFullBackup(byte[] raw, char[] password) {
        try {
            if (raw == null || raw.length == 0 || raw.length > MAX_BACKUP_BYTES) return null;
            if (password == null || password.length < 8) return null;
            Context context = Utils.getContext();
            if (context == null) return null;
            JSONObject envelope = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (!"mega-extra-full-backup".equals(envelope.optString("magic", ""))) return null;
            byte[] salt = Base64.decode(envelope.getString("salt"), Base64.NO_WRAP);
            byte[] iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP);
            byte[] ciphertext = Base64.decode(envelope.getString("ciphertext"), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, deriveBackupKey(password, salt),
                    new GCMParameterSpec(128, iv));
            JSONObject plain = new JSONObject(
                    new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8));
            if (plain.optInt("version", 0) != 2) return null;

            int restoredSettings = restoreCatalogSettings(plain.optJSONObject("settings_all"));
            JSONObject known = plain.optJSONObject("known_settings");
            if (known != null) {
                new BooleanSetting("newx.content.post_filtering.enabled", true)
                        .save(known.optBoolean("post_filtering_enabled", true));
                new StringSetting("newx.content.post_filtering.rules", "")
                        .save(known.optString("post_filtering_rules", ""));
            }
            JSONObject prefsDump = plain.optJSONObject("prefs");
            int restoredPrefs = 0;
            if (prefsDump != null) {
                restoredPrefs += restorePrefs(
                        context.getSharedPreferences("mega_local", Context.MODE_PRIVATE),
                        prefsDump.optJSONObject("mega_local"));
                restoredPrefs += restorePrefs(prefs(), prefsDump.optJSONObject(PREFS_NAME));
            }
            // Caches derived from restored prefs must not serve stale rules.
            synchronized (LOCK) {
                scorePatterns = null;
                scoreValues = null;
                scoreSource = null;
                expiryMuteCache = null;
            }
            synchronized (MegaExtra.class) {
                statsSeenCache = null;
                statsSeenDirty = false;
            }
            if (enabled(SETTING_GHOST)) scheduleGhostAlarms();
            return restoredSettings + " setting, " + restoredPrefs + " data lokal dipulihkan";
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int restoreCatalogSettings(JSONObject settings) {
        if (settings == null) return 0;
        int restored = 0;
        Iterator<String> keys = settings.keys();
        while (keys.hasNext()) {
            String id = keys.next();
            try {
                JSONObject entry = settings.optJSONObject(id);
                if (entry == null) continue;
                Setting<?> setting = SettingsRegistry.settingOrNull(id);
                if (setting == null) continue;
                String type = entry.optString("t", "");
                if ("b".equals(type) && setting instanceof BooleanSetting booleanSetting) {
                    booleanSetting.save(entry.optBoolean("v", false));
                    restored++;
                } else if ("s".equals(type) && setting instanceof StringSetting stringSetting) {
                    stringSetting.save(entry.optString("v", ""));
                    restored++;
                } else if ("ss".equals(type)
                        && setting instanceof StringSetSetting stringSetSetting) {
                    Set<String> values = new LinkedHashSet<>();
                    JSONArray array = entry.optJSONArray("v");
                    if (array != null) {
                        for (int i = 0; i < array.length(); i++) {
                            values.add(array.optString(i, ""));
                        }
                    }
                    stringSetSetting.save(values);
                    restored++;
                }
            } catch (Throwable ignored) { }
        }
        return restored;
    }

    private static int restorePrefs(SharedPreferences prefs, JSONObject dump) {
        if (prefs == null || dump == null) return 0;
        SharedPreferences.Editor editor = prefs.edit();
        int restored = 0;
        Iterator<String> keys = dump.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (BACKUP_PREF_EXCLUDES.contains(key)) continue;
            try {
                JSONObject item = dump.optJSONObject(key);
                if (item == null) continue;
                switch (item.optString("t", "")) {
                    case "s" -> editor.putString(key, item.optString("v", ""));
                    case "b" -> editor.putBoolean(key, item.optBoolean("v", false));
                    case "l" -> editor.putLong(key, item.optLong("v", 0L));
                    case "i" -> editor.putInt(key, item.optInt("v", 0));
                    case "f" -> editor.putFloat(key, (float) item.optDouble("v", 0.0));
                    case "ss" -> {
                        Set<String> values = new LinkedHashSet<>();
                        JSONArray array = item.optJSONArray("v");
                        if (array != null) {
                            for (int i = 0; i < array.length(); i++) {
                                values.add(array.optString(i, ""));
                            }
                        }
                        editor.putStringSet(key, values);
                    }
                    default -> {
                        continue;
                    }
                }
                restored++;
            } catch (Throwable ignored) { }
        }
        editor.apply();
        return restored;
    }

    private static SecretKeySpec deriveBackupKey(char[] password, byte[] salt) throws Exception {
        byte[] keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(
                        password, salt, BACKUP_PBKDF2_ITERATIONS, 256))
                .getEncoded();
        return new SecretKeySpec(keyBytes, "AES");
    }

    // ================= one-hand floating button (885/886) =================
    // In-app only: a draggable button attached to the resumed activity's
    // decor view (the same lifecycle surface the undo dialog uses). No
    // overlay permission, nothing drawn over other apps. Tap opens a menu
    // of thumb-reachable actions; long-press flips the dock side.

    private static final String KEY_ONE_HAND_SIDE = "one_hand_side"; // "left"/"right"
    private static final String KEY_ONE_HAND_Y = "one_hand_y_fraction";
    private static WeakReference<Activity> oneHandActivity = new WeakReference<>(null);
    private static WeakReference<View> oneHandButton = new WeakReference<>(null);

    private static void registerOneHandLifecycle() {
        Context context = Utils.getContext();
        if (context == null) return;
        Context appContext = context.getApplicationContext();
        if (!(appContext instanceof Application application)) return;
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityCreated(Activity activity, Bundle state) { }

                    @Override
                    public void onActivityStarted(Activity activity) { }

                    @Override
                    public void onActivityResumed(Activity activity) {
                        if (enabled(SETTING_ONE_HAND)) {
                            new Handler(Looper.getMainLooper()).postDelayed(
                                    () -> attachOneHandButton(activity), 350L);
                        }
                    }

                    @Override
                    public void onActivityPaused(Activity activity) {
                        detachOneHandButton(activity);
                    }

                    @Override
                    public void onActivityStopped(Activity activity) { }

                    @Override
                    public void onActivitySaveInstanceState(Activity activity, Bundle state) { }

                    @Override
                    public void onActivityDestroyed(Activity activity) {
                        detachOneHandButton(activity);
                    }
                });
    }

    private static boolean isSettingsActivity(Activity activity) {
        String name = activity.getClass().getName();
        return name.contains("PikoSettings") || name.contains("NewXSettings");
    }

    static void attachOneHandButton(Activity activity) {
        try {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            if (!enabled(SETTING_ONE_HAND) || isSettingsActivity(activity)) return;
            detachOneHandButton(null);
            View decor = activity.getWindow() == null
                    ? null : activity.getWindow().getDecorView();
            if (!(decor instanceof ViewGroup root)) return;

            float density = activity.getResources().getDisplayMetrics().density;
            int size = (int) (52 * density);
            TextView button = new TextView(activity);
            button.setText("☰");
            button.setTextSize(20f);
            button.setTextColor(Color.WHITE);
            button.setGravity(Gravity.CENTER);
            GradientDrawable background = new GradientDrawable();
            background.setShape(GradientDrawable.OVAL);
            background.setColor(0xCC1D9BF0);
            button.setBackground(background);
            button.setContentDescription("Tombol satu tangan piko");

            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
            boolean left = "left".equals(prefString(KEY_ONE_HAND_SIDE, "right"));
            params.gravity = Gravity.TOP | (left ? Gravity.START : Gravity.END);
            params.topMargin = oneHandTopMargin(activity, size);
            params.leftMargin = left ? (int) (10 * density) : 0;
            params.rightMargin = left ? 0 : (int) (10 * density);
            root.addView(button, params);

            final float[] down = new float[4]; // rawX, rawY, startTop, moved
            button.setOnTouchListener((view, event) -> {
                ViewGroup.LayoutParams rawParams = view.getLayoutParams();
                if (!(rawParams instanceof FrameLayout.LayoutParams layout)) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        down[0] = event.getRawX();
                        down[1] = event.getRawY();
                        down[2] = layout.topMargin;
                        down[3] = 0f;
                        return true;
                    }
                    case MotionEvent.ACTION_MOVE -> {
                        float dy = event.getRawY() - down[1];
                        if (Math.abs(dy) > 12 * density
                                || Math.abs(event.getRawX() - down[0]) > 12 * density) {
                            down[3] = 1f;
                        }
                        int maxTop = Math.max(0, root.getHeight() - size);
                        layout.topMargin = (int) Math.max(0,
                                Math.min(maxTop, down[2] + dy));
                        view.setLayoutParams(layout);
                        return true;
                    }
                    case MotionEvent.ACTION_UP -> {
                        if (down[3] == 0f) {
                            showOneHandMenu(activity);
                        } else if (root.getHeight() > size) {
                            putPrefString(KEY_ONE_HAND_Y, String.valueOf(
                                    layout.topMargin / (float) (root.getHeight() - size)));
                        }
                        return true;
                    }
                    default -> {
                        return false;
                    }
                }
            });
            button.setOnLongClickListener(view -> {
                toggleOneHandSide();
                attachOneHandButton(activity);
                return true;
            });
            oneHandActivity = new WeakReference<>(activity);
            oneHandButton = new WeakReference<>(button);
        } catch (Throwable ignored) { }
    }

    private static int oneHandTopMargin(Activity activity, int size) {
        int height = activity.getResources().getDisplayMetrics().heightPixels;
        float fraction = 0.62f;
        try {
            fraction = Float.parseFloat(prefString(KEY_ONE_HAND_Y, "0.62"));
        } catch (Throwable ignored) { }
        fraction = Math.max(0f, Math.min(1f, fraction));
        return (int) (fraction * Math.max(0, height - size));
    }

    private static void detachOneHandButton(Activity onlyFor) {
        try {
            Activity attached = oneHandActivity.get();
            if (onlyFor != null && attached != onlyFor) return;
            View button = oneHandButton.get();
            if (button != null && button.getParent() instanceof ViewGroup parent) {
                parent.removeView(button);
            }
            oneHandButton = new WeakReference<>(null);
            oneHandActivity = new WeakReference<>(null);
        } catch (Throwable ignored) { }
    }

    public static String oneHandSide() {
        return "left".equals(prefString(KEY_ONE_HAND_SIDE, "right")) ? "left" : "right";
    }

    public static void toggleOneHandSide() {
        putPrefString(KEY_ONE_HAND_SIDE, "left".equals(oneHandSide()) ? "right" : "left");
        Utils.showToastShort("Tombol satu tangan: sisi "
                + ("left".equals(oneHandSide()) ? "kiri" : "kanan"));
    }

    public static void resetOneHandPosition() {
        putPrefString(KEY_ONE_HAND_Y, "0.62");
    }

    private static void showOneHandMenu(Activity activity) {
        try {
            String[] items = {
                    "Buat post", "Cari", "Bookmark", "Scroll ke atas",
                    "Kembali", "Pengaturan piko", "Pindah sisi tombol",
            };
            new AlertDialog.Builder(activity)
                    .setTitle("Satu tangan")
                    .setItems(items, (dialog, which) -> {
                        switch (which) {
                            case 0 -> openComposer(activity, "");
                            case 1 -> openXLink(activity, "https://x.com/search");
                            case 2 -> openXLink(activity, "https://x.com/i/bookmarks");
                            case 3 -> scrollToTop(activity);
                            case 4 -> activity.onBackPressed();
                            case 5 -> openPikoSettings(activity);
                            case 6 -> {
                                toggleOneHandSide();
                                attachOneHandButton(activity);
                            }
                            default -> { }
                        }
                    })
                    .show();
        } catch (Throwable ignored) { }
    }

    private static void openXLink(Activity activity, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.setPackage(activity.getPackageName());
            activity.startActivity(intent);
        } catch (Throwable ignored) {
            Utils.showToastShort("Link tidak terbuka di aplikasi X");
        }
    }

    private static void openPikoSettings(Activity activity) {
        try {
            Intent intent = new Intent();
            intent.setClassName(activity.getPackageName(),
                    "app.morphe.extension.newx.settings.NewXSettingsActivity");
            activity.startActivity(intent);
        } catch (Throwable ignored) {
            Utils.showToastShort("Pengaturan piko tidak terbuka");
        }
    }

    /**
     * Best-effort scroll-to-top: X timelines are Compose, so there may be
     * no RecyclerView to drive. Tries the largest scrollable descendant;
     * honest toast when nothing scrollable is found.
     */
    private static void scrollToTop(Activity activity) {
        try {
            View decor = activity.getWindow() == null
                    ? null : activity.getWindow().getDecorView();
            View target = decor == null ? null : largestScrollable(decor);
            if (target == null) {
                Utils.showToastShort("Tidak ada daftar yang bisa di-scroll ke atas di layar ini");
                return;
            }
            // RecyclerView API via reflection: the extension has no
            // RecyclerView compile dependency guarantee.
            try {
                target.getClass().getMethod("smoothScrollToPosition", int.class)
                        .invoke(target, 0);
                return;
            } catch (Throwable ignored) { }
            target.scrollTo(0, 0);
        } catch (Throwable ignored) { }
    }

    private static View largestScrollable(View view) {
        View best = null;
        long bestArea = 0L;
        java.util.ArrayDeque<View> stack = new java.util.ArrayDeque<>();
        stack.push(view);
        int visited = 0;
        while (!stack.isEmpty() && visited < 400) {
            View current = stack.pop();
            visited++;
            if (current.canScrollVertically(-1)) {
                long area = (long) current.getWidth() * current.getHeight();
                if (area > bestArea) {
                    bestArea = area;
                    best = current;
                }
            }
            if (current instanceof ViewGroup group) {
                for (int i = 0; i < group.getChildCount(); i++) {
                    stack.push(group.getChildAt(i));
                }
            }
        }
        return best;
    }
}
