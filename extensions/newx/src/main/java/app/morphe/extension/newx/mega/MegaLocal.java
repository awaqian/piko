package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.featureswitches.FeatureSwitchStore;
import app.morphe.extension.newx.utils.NewXUtils;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.BooleanSetting;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

/**
 * Local-only mega features (RE reports 2026-12-18, letters B/C/E/F/H/I and
 * gila X/Y/Z/AC/T). Everything here runs on-device: no bulk server actions,
 * no credential/session storage, no logging of personal data.
 *
 * <p>Coordinator contract: {@link #init()} once at app start and
 * {@link #INTERCEPTOR} installed on every OkHttp client (see MegaFeatures).
 * E (undo delay) is enforced in the interceptor itself: a create-post
 * request is held on its OkHttp thread while a cancel dialog/notification
 * is shown, so no composer hook is needed. Other helpers are called by
 * their UI hooks (timeline adapter, post menu, DM screen).
 */
public final class MegaLocal {
    private MegaLocal() { }

    // ---- Setting IDs (registered by the settings patch, read per use) ----
    public static final String SETTING_HIDE_SEEN = "newx.advanced.mega_hide_seen";               // B
    public static final String SETTING_PIP_AUDIO_ONLY = "newx.advanced.mega_pip_audio_only";     // C
    public static final String SETTING_UNDO_DELAY = "newx.advanced.mega_undo_delay";             // E
    public static final String SETTING_DM_GHOST = "newx.advanced.mega_dm_ghost";                 // F
    public static final String SETTING_COPY_TEXT = "newx.advanced.mega_copy_text";               // H
    public static final String SETTING_HIDE_METRICS = "newx.advanced.mega_hide_metrics";         // I
    public static final String SETTING_SCHEDULER_SPLITTER = "newx.advanced.mega_scheduler_splitter"; // X
    public static final String SETTING_REGEX_FILTER = "newx.advanced.mega_regex_filter";         // Y
    public static final String SETTING_VISIBILITY_ANALYTICS = "newx.advanced.mega_visibility_analytics"; // Z
    public static final String SETTING_LOCAL_BACKUP = "newx.advanced.mega_local_backup";         // AC
    // T: multi-account vault. WARNING (ToS): using multiple accounts to evade
    // enforcement can violate X's Terms of Service. This vault only stores
    // non-secret profile metadata for the user's own legitimate accounts;
    // it never stores cookies, passwords, or session tokens, and it does
    // not switch sessions. Safety is not promised.
    public static final String SETTING_MULTI_ACCOUNT_VAULT = "newx.advanced.mega_multi_account_vault"; // T

    private static final String PREFS_NAME = "mega_local";
    private static final int MAX_SEEN = 3000;
    private static final int MAX_PATTERNS = 100;
    private static final int MAX_PATTERN_LENGTH = 500;
    private static final int MAX_MUTE = 500;
    private static final int MAX_DRAFTS = 200;
    private static final int MAX_DRAFT_LENGTH = 50_000;
    private static final int MAX_ANALYTICS_IDS = 500;
    private static final int MAX_PROFILES = 20;
    private static final int MAX_BODY_INSPECT = 65_536;
    private static final long MAX_BACKUP_BYTES = 5L * 1024 * 1024;
    private static final long DEFAULT_UNDO_DELAY_MS = 5_000L;
    private static final long MAX_UNDO_DELAY_MS = 30_000L;

    private static final Object LOCK = new Object();
    private static boolean initialized;

    /** F (DM ghost) + Z (own-impression sighting) interceptor. */
    public static final Interceptor INTERCEPTOR = new MegaLocalInterceptor();

    public static boolean enabled(String settingId, boolean defaultValue) {
        try {
            return SettingsRegistry.getBooleanOrDefault(settingId, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public static boolean isHideSeenEnabled() { return enabled(SETTING_HIDE_SEEN, false); }
    public static boolean isPipAudioOnlyEnabled() { return enabled(SETTING_PIP_AUDIO_ONLY, false); }
    public static boolean isUndoDelayEnabled() { return enabled(SETTING_UNDO_DELAY, false); }
    public static boolean isDmGhostEnabled() { return enabled(SETTING_DM_GHOST, false); }
    public static boolean isCopyTextEnabled() { return enabled(SETTING_COPY_TEXT, true); }
    public static boolean isHideMetricsEnabled() { return enabled(SETTING_HIDE_METRICS, false); }
    public static boolean isSchedulerSplitterEnabled() { return enabled(SETTING_SCHEDULER_SPLITTER, false); }
    public static boolean isRegexFilterEnabled() { return enabled(SETTING_REGEX_FILTER, false); }
    public static boolean isVisibilityAnalyticsEnabled() { return enabled(SETTING_VISIBILITY_ANALYTICS, false); }
    public static boolean isLocalBackupEnabled() { return enabled(SETTING_LOCAL_BACKUP, false); }
    public static boolean isMultiAccountVaultEnabled() { return enabled(SETTING_MULTI_ACCOUNT_VAULT, false); }

    /**
     * One-time flag presets. C: audio-only + native PiP entry points.
     * F: read-receipt/seen-count flags off — note the flag names gate the
     * settings surface, so the interceptor below is the authoritative
     * block for mark-read traffic. Flag presets need an app restart.
     */
    public static void init() {
        synchronized (LOCK) {
            if (initialized) return;
            initialized = true;
        }
        try {
            // Track the resumed activity so the E undo dialog can attach
            // to whatever screen is showing when a post is held.
            NewXUtils.initialize(Utils.getContext());
        } catch (Throwable ignored) { }
        try {
            if (isPipAudioOnlyEnabled()) {
                flag("has_audio_only_enabled", true);
                flag("is_audio_only_enabled", true);
                flag("native_picture_in_picture", true);
                flag("picture_in_picture", true);
            }
            if (isDmGhostEnabled()) {
                flag("xchat_read_receipts_setting_enabled", false);
                flag("xchat_group_seen_counts_enabled", false);
            }
            if (isHideSeenEnabled()) {
                flag("x_android_seen_posts_room_store_enabled", true);
            }
        } catch (Throwable ignored) {
            // Presets are best-effort; helpers below still work without them.
        }
    }

    private static void flag(String name, boolean value) {
        try {
            FeatureSwitchStore.registerPatchOverride(name, value);
        } catch (Throwable ignored) {
            // Conflicting override elsewhere: user override wins anyway.
        }
    }

    private static SharedPreferences prefs() {
        try {
            Context context = Utils.getContext();
            if (context == null) return null;
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String prefString(String key, String fallback) {
        try {
            SharedPreferences prefs = prefs();
            if (prefs == null) return fallback;
            String value = prefs.getString(key, fallback);
            return value == null ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void putPrefString(String key, String value) {
        try {
            SharedPreferences prefs = prefs();
            if (prefs != null) prefs.edit().putString(key, value).apply();
        } catch (Throwable ignored) { }
    }

    // ================= B: hide seen posts (local store) =================

    private static final String KEY_SEEN = "mega_seen_ids";
    private static LinkedHashSet<String> seenCache;
    private static boolean seenLoaded;

    private static LinkedHashSet<String> seenSetLocked() {
        if (seenCache == null) seenCache = new LinkedHashSet<>();
        if (!seenLoaded) {
            seenLoaded = true;
            try {
                JSONArray array = new JSONArray(prefString(KEY_SEEN, "[]"));
                for (int i = 0; i < array.length() && seenCache.size() < MAX_SEEN; i++) {
                    String id = array.optString(i, "");
                    if (!id.isEmpty()) seenCache.add(id);
                }
            } catch (Throwable ignored) { }
        }
        return seenCache;
    }

    private static void persistSeenLocked() {
        try {
            JSONArray array = new JSONArray();
            for (String id : seenCache) array.put(id);
            putPrefString(KEY_SEEN, array.toString());
        } catch (Throwable ignored) { }
    }

    /** Record a post as seen. No-op unless B is enabled. */
    public static void markSeen(String postId) {
        if (postId == null || postId.isEmpty() || postId.length() > 64) return;
        if (!isHideSeenEnabled()) return;
        synchronized (LOCK) {
            try {
                LinkedHashSet<String> seen = seenSetLocked();
                if (!seen.add(postId)) return;
                while (seen.size() > MAX_SEEN) {
                    java.util.Iterator<String> it = seen.iterator();
                    if (!it.hasNext()) break;
                    it.next();
                    it.remove();
                }
                persistSeenLocked();
            } catch (Throwable ignored) { }
        }
    }

    public static boolean isSeen(String postId) {
        if (postId == null || postId.isEmpty()) return false;
        synchronized (LOCK) {
            try {
                return seenSetLocked().contains(postId);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /** Return only the ids not yet seen (all ids when B is off). */
    public static List<String> filterUnseen(List<String> postIds) {
        List<String> result = new ArrayList<>();
        if (postIds == null) return result;
        boolean active = isHideSeenEnabled();
        for (String id : postIds) {
            if (id == null) continue;
            if (!active || !isSeen(id)) result.add(id);
        }
        return result;
    }

    public static int seenCount() {
        synchronized (LOCK) {
            try {
                return seenSetLocked().size();
            } catch (Throwable ignored) {
                return 0;
            }
        }
    }

    public static void clearSeen() {
        synchronized (LOCK) {
            try {
                seenSetLocked().clear();
                persistSeenLocked();
            } catch (Throwable ignored) { }
        }
    }

    // ================= Y: regex filter + own mute list (local only) =================
    // Filtering is purely local. The mute list is a preview list the user
    // maintains; nothing here sends mute/block/unfollow actions to the
    // server, in bulk or otherwise. Any server action stays a manual,
    // per-account confirmation outside this class.

    private static final String KEY_REGEX = "mega_regex_patterns";
    private static final String KEY_MUTE = "mega_mute_list";
    private static List<Pattern> compiledPatterns;
    private static String compiledSource;

    /** Store newline-separated regex patterns (capped, invalid lines kept but skipped at match time). */
    public static void setRegexPatterns(String newlineSeparated) {
        try {
            List<String> lines = splitLines(newlineSeparated, MAX_PATTERNS, MAX_PATTERN_LENGTH);
            putPrefString(KEY_REGEX, String.join("\n", lines));
            synchronized (LOCK) {
                compiledPatterns = null;
                compiledSource = null;
            }
        } catch (Throwable ignored) { }
    }

    public static String getRegexPatterns() {
        return prefString(KEY_REGEX, "");
    }

    /** Store the user's own mute-preview list (one @handle per line, @ optional). */
    public static void setMuteList(String newlineSeparated) {
        try {
            List<String> lines = splitLines(newlineSeparated, MAX_MUTE, 64);
            List<String> normalized = new ArrayList<>();
            for (String line : lines) {
                String handle = normalizeHandle(line);
                if (!handle.isEmpty() && !normalized.contains(handle)) normalized.add(handle);
            }
            putPrefString(KEY_MUTE, String.join("\n", normalized));
        } catch (Throwable ignored) { }
    }

    public static String getMuteList() {
        return prefString(KEY_MUTE, "");
    }

    /** Preview list for manual confirmation elsewhere; never auto-applied to the server. */
    public static List<String> mutePreviewList() {
        return splitLines(getMuteList(), MAX_MUTE, 64);
    }

    private static List<String> splitLines(String value, int maxLines, int maxLength) {
        List<String> lines = new ArrayList<>();
        if (value == null) return lines;
        for (String raw : value.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.length() > maxLength) line = line.substring(0, maxLength);
            lines.add(line);
            if (lines.size() >= maxLines) break;
        }
        return lines;
    }

    private static String normalizeHandle(String author) {
        if (author == null) return "";
        String handle = author.trim().toLowerCase(Locale.ROOT);
        if (handle.startsWith("@")) handle = handle.substring(1);
        return handle;
    }

    private static List<Pattern> patterns() {
        String source = getRegexPatterns();
        synchronized (LOCK) {
            if (compiledPatterns != null && source.equals(compiledSource)) return compiledPatterns;
            List<Pattern> compiled = new ArrayList<>();
            for (String line : splitLines(source, MAX_PATTERNS, MAX_PATTERN_LENGTH)) {
                try {
                    compiled.add(Pattern.compile(line, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
                } catch (PatternSyntaxException ignored) {
                    // Invalid user regex: skip it, never crash the timeline.
                }
            }
            compiledPatterns = compiled;
            compiledSource = source;
            return compiled;
        }
    }

    /** True when the post matches the user's regex set or mute-preview list. Local hide only. */
    public static boolean shouldHide(String text, String author) {
        try {
            if (!isRegexFilterEnabled()) return false;
            String handle = normalizeHandle(author);
            if (!handle.isEmpty() && mutePreviewList().contains(handle)) return true;
            if (text == null || text.isEmpty()) return false;
            String sample = text.length() > 4000 ? text.substring(0, 4000) : text;
            for (Pattern pattern : patterns()) {
                try {
                    if (pattern.matcher(sample).find()) return true;
                } catch (Throwable ignored) { }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ================= E: client-side undo (delayed send) =================

    private static final String KEY_UNDO_DELAY_MS = "mega_undo_delay_ms";

    /** Delay before a composed post is actually sent; 0 when E is off. */
    public static long undoDelayMs() {
        if (!isUndoDelayEnabled()) return 0L;
        try {
            long value = Long.parseLong(prefString(KEY_UNDO_DELAY_MS, ""));
            return Math.max(0L, Math.min(MAX_UNDO_DELAY_MS, value));
        } catch (Throwable ignored) {
            return DEFAULT_UNDO_DELAY_MS;
        }
    }

    public static void setUndoDelayMs(long delayMs) {
        long clamped = Math.max(0L, Math.min(MAX_UNDO_DELAY_MS, delayMs));
        putPrefString(KEY_UNDO_DELAY_MS, Long.toString(clamped));
    }

    /** Cancel handle for a scheduled send. */
    public static final class UndoToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean done = new AtomicBoolean(false);
        private volatile Runnable pending;
        private volatile Handler handler;

        private UndoToken() { }

        /** Cancel before it fires. Returns true if cancellation won the race. */
        public boolean cancel() {
            if (done.get()) return false;
            boolean won = cancelled.compareAndSet(false, true);
            try {
                Handler h = handler;
                Runnable r = pending;
                if (h != null && r != null) h.removeCallbacks(r);
            } catch (Throwable ignored) { }
            return won;
        }

        public boolean isCancelled() { return cancelled.get(); }
        public boolean isDone() { return done.get(); }
    }

    /** Run {@code action} on the main thread after {@code delayMs}, unless cancelled. */
    public static UndoToken schedule(Runnable action, long delayMs) {
        UndoToken token = new UndoToken();
        if (action == null) {
            token.done.set(true);
            return token;
        }
        try {
            Handler handler = new Handler(Looper.getMainLooper());
            Runnable wrapper = () -> {
                if (token.cancelled.get()) return;
                if (!token.done.compareAndSet(false, true)) return;
                try {
                    action.run();
                } catch (Throwable ignored) { }
            };
            token.handler = handler;
            token.pending = wrapper;
            handler.postDelayed(wrapper, Math.max(0L, Math.min(MAX_UNDO_DELAY_MS, delayMs)));
        } catch (Throwable ignored) {
            token.done.set(true);
        }
        return token;
    }

    /** Schedule a send using the configured undo delay (immediate when E is off). */
    public static UndoToken scheduleUndo(Runnable sendAction) {
        return schedule(sendAction, undoDelayMs());
    }

    // E enforcement: the interceptor holds the create-post request on its
    // OkHttp thread for undoDelayMs(). Three cancel surfaces act on the
    // same pending registry, so the user can stop the post right where
    // they are: (1) an AlertDialog on the currently resumed activity,
    // (2) a heads-up notification with a Batalkan action (receiver
    // declared in the manifest by MegaPatch), (3) the Advanced settings
    // action "Cancel pending post" (order 749) as a last resort.
    // State machine per pending send: 0 held, 1 cancelled, 2 released
    // (sent now or delay expired). Exactly one transition wins, so a
    // cancel tapped after the delay expires can never eat a sent post,
    // and a post cancelled in time is never forwarded to the server.

    private static final int UNDO_STATE_HELD = 0;
    private static final int UNDO_STATE_CANCELLED = 1;
    private static final int UNDO_STATE_RELEASED = 2;
    /** Bodies larger than this are not text mutations; never held/inspected. */
    private static final long MAX_UNDO_BODY_BYTES = 256L * 1024L;
    private static final String UNDO_CHANNEL_ID = "piko_mega_undo_delay";
    private static final int UNDO_NOTIFICATION_BASE = 0x554E4400;
    public static final String EXTRA_UNDO_ID = "mega_undo_id";
    public static final String EXTRA_UNDO_ACTION = "mega_undo_action";
    public static final String UNDO_ACTION_CANCEL = "cancel";
    public static final String UNDO_ACTION_SEND_NOW = "send_now";
    private static final Pattern OPERATION_NAME_PATTERN = Pattern.compile(
            "\"operationname\"\\s*:\\s*\"([a-z0-9_]+)\"");

    private static final class PendingSend {
        final long id;
        final long deadlineMs;
        final AtomicInteger state = new AtomicInteger(UNDO_STATE_HELD);
        final CountDownLatch wake = new CountDownLatch(1);
        final AtomicBoolean dialogShown = new AtomicBoolean(false);
        volatile Runnable dismissDialog;

        PendingSend(long id, long delayMs) {
            this.id = id;
            this.deadlineMs = System.currentTimeMillis() + delayMs;
        }

        long remainingMs() {
            return Math.max(0L, deadlineMs - System.currentTimeMillis());
        }
    }

    private static final AtomicLong NEXT_PENDING_ID = new AtomicLong(1L);
    private static final ConcurrentHashMap<Long, PendingSend> PENDING_SENDS =
            new ConcurrentHashMap<>();

    /** Number of posts currently held by the undo delay. */
    public static int pendingPostCount() {
        return PENDING_SENDS.size();
    }

    /** Cancel one held post. True only if it was still held. */
    public static boolean cancelPendingPost(long id) {
        PendingSend pending = PENDING_SENDS.get(id);
        return pending != null && transitionPending(pending, UNDO_STATE_CANCELLED);
    }

    /** Send one held post immediately instead of waiting out the delay. */
    public static boolean sendPendingPostNow(long id) {
        PendingSend pending = PENDING_SENDS.get(id);
        return pending != null && transitionPending(pending, UNDO_STATE_RELEASED);
    }

    /** Cancel every held post (Settings action 749). Returns how many. */
    public static int cancelAllPendingPosts() {
        int cancelled = 0;
        for (PendingSend pending : PENDING_SENDS.values()) {
            if (transitionPending(pending, UNDO_STATE_CANCELLED)) cancelled++;
        }
        return cancelled;
    }

    private static boolean transitionPending(PendingSend pending, int target) {
        if (!pending.state.compareAndSet(UNDO_STATE_HELD, target)) return false;
        pending.wake.countDown();
        return true;
    }

    /**
     * Hold a create-post request for the undo delay. Returns true when the
     * user cancelled in time (caller must not forward the request).
     * Fail-open: any internal error releases the post unchanged, because
     * losing a post to a feature bug is worse than sending it.
     */
    private static boolean holdForUndo(long delayMs) {
        PendingSend pending = new PendingSend(NEXT_PENDING_ID.getAndIncrement(), delayMs);
        PENDING_SENDS.put(pending.id, pending);
        try {
            showUndoSurfaces(pending, delayMs);
            boolean woke = pending.wake.await(delayMs, TimeUnit.MILLISECONDS);
            if (!woke) {
                // Delay expired: claim the release. If a cancel raced us
                // and won, state is CANCELLED and we honour it.
                transitionPending(pending, UNDO_STATE_RELEASED);
            }
            return pending.state.get() == UNDO_STATE_CANCELLED;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            // OkHttp thread interrupted (call cancelled upstream): do not
            // swallow a post the user did not cancel here.
            return pending.state.get() == UNDO_STATE_CANCELLED;
        } catch (Throwable ignored) {
            return pending.state.get() == UNDO_STATE_CANCELLED;
        } finally {
            PENDING_SENDS.remove(pending.id);
            clearUndoSurfaces(pending);
        }
    }

    private static void showUndoSurfaces(PendingSend pending, long delayMs) {
        long seconds = Math.max(1L, (delayMs + 999L) / 1000L);
        toast(Utils.getContext(),
                "Post dikirim dalam " + seconds + " detik \u2014 ketuk Batalkan post untuk membatalkan");
        showUndoNotification(pending, delayMs, seconds);
        // Dialog on the resumed activity: try now, and once more after
        // the composer activity has finished closing (the first attempt
        // can land on the finishing composer and fail to attach).
        Handler main = new Handler(Looper.getMainLooper());
        main.post(() -> tryShowUndoDialog(pending, seconds));
        main.postDelayed(() -> {
            if (!pending.dialogShown.get()
                    && pending.state.get() == UNDO_STATE_HELD
                    && pending.remainingMs() > 800L) {
                tryShowUndoDialog(pending, seconds);
            }
        }, 700L);
    }

    private static void tryShowUndoDialog(PendingSend pending, long seconds) {
        if (pending.state.get() != UNDO_STATE_HELD || pending.dialogShown.get()) return;
        try {
            NewXUtils.initialize(Utils.getContext());
            Activity activity = NewXUtils.findUsableActivity(null);
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("Post ditahan (undo delay)")
                    .setMessage("Post dikirim dalam " + seconds
                            + " detik. Batalkan sekarang kalau belum yakin.")
                    .setNegativeButton("Batalkan post", (d, w) -> {
                        if (cancelPendingPost(pending.id)) {
                            toast(Utils.getContext(), "Post dibatalkan, tidak terkirim");
                        }
                    })
                    .setPositiveButton("Kirim sekarang", (d, w) -> sendPendingPostNow(pending.id))
                    .setCancelable(false)
                    .create();
            pending.dismissDialog = () -> {
                try {
                    if (dialog.isShowing()) dialog.dismiss();
                } catch (Throwable ignored) { }
            };
            dialog.show();
            pending.dialogShown.set(true);
            // Live countdown so the remaining window is never a guess.
            Handler main = new Handler(Looper.getMainLooper());
            Runnable countdown = new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!dialog.isShowing()
                                || pending.state.get() != UNDO_STATE_HELD) return;
                        long left = Math.max(1L, (pending.remainingMs() + 999L) / 1000L);
                        dialog.setMessage("Post dikirim dalam " + left
                                + " detik. Batalkan sekarang kalau belum yakin.");
                        main.postDelayed(this, 500L);
                    } catch (Throwable ignored) { }
                }
            };
            main.postDelayed(countdown, 500L);
            // The hold may have resolved while the dialog was attaching.
            if (pending.state.get() != UNDO_STATE_HELD) pending.dismissDialog.run();
        } catch (Throwable ignored) {
            // No usable activity (composer finishing, app backgrounded):
            // the notification + Settings action remain as cancel paths.
        }
    }

    private static void showUndoNotification(PendingSend pending, long delayMs, long seconds) {
        try {
            Context context = Utils.getContext();
            if (context == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        UNDO_CHANNEL_ID, "Piko undo delay",
                        NotificationManager.IMPORTANCE_HIGH);
                channel.enableVibration(true);
                channel.setVibrationPattern(new long[]{0L, 50L});
                manager.createNotificationChannel(channel);
            }
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(context, UNDO_CHANNEL_ID)
                    : new Notification.Builder(context);
            builder.setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("Post dikirim dalam " + seconds + " detik")
                    .setContentText("Ketuk Batalkan post untuk membatalkan sebelum terkirim.")
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Batalkan post",
                            undoPendingIntent(context, pending.id, UNDO_ACTION_CANCEL))
                    .addAction(android.R.drawable.ic_menu_send, "Kirim sekarang",
                            undoPendingIntent(context, pending.id, UNDO_ACTION_SEND_NOW));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setTimeoutAfter(delayMs + 1_000L);
            }
            manager.notify(undoNotificationId(pending.id), builder.build());
        } catch (Throwable ignored) { }
    }

    private static PendingIntent undoPendingIntent(Context context, long id, String action) {
        Intent intent = new Intent(context, MegaUndoCancelReceiver.class);
        intent.setAction("app.morphe.extension.newx.mega.UNDO_" + action + "_" + id);
        intent.putExtra(EXTRA_UNDO_ID, id);
        intent.putExtra(EXTRA_UNDO_ACTION, action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(
                context, (int) (id * 2L + (UNDO_ACTION_CANCEL.equals(action) ? 0L : 1L)),
                intent, flags);
    }

    private static int undoNotificationId(long id) {
        return UNDO_NOTIFICATION_BASE + (int) (id % 1000L);
    }

    private static void clearUndoSurfaces(PendingSend pending) {
        try {
            Context context = Utils.getContext();
            if (context != null) {
                NotificationManager manager = (NotificationManager)
                        context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) manager.cancel(undoNotificationId(pending.id));
            }
        } catch (Throwable ignored) { }
        Runnable dismiss = pending.dismissDialog;
        if (dismiss != null) {
            try {
                new Handler(Looper.getMainLooper()).post(dismiss);
            } catch (Throwable ignored) { }
        }
    }

    /**
     * Response for a post the user cancelled while held. Deliberately a
     * synthetic HTTP 403 with a GraphQL-style errors body, NOT an
     * IOException and NOT a fake success:
     * - IOException looks like a network failure, which X queues for
     *   automatic retry (offline outbox) \u2014 the cancelled post could
     *   still be sent later, defeating the undo.
     * - A fake 200 success would clear the composer/draft and can crash
     *   response parsing that expects a created-post id.
     * - A definitive 4xx error is not retried, is shown to the user as a
     *   failed send, and keeps X on its failure path where the draft is
     *   retained instead of silently vanishing.
     */
    private static Response cancelledPostResponse(Request request) {
        String body = "{\"errors\":[{\"message\":\"Post dibatalkan oleh pengguna "
                + "(piko undo delay)\",\"code\":403}]}";
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Cancelled by user (piko undo delay)")
                .body(ResponseBody.create(
                        body.getBytes(StandardCharsets.UTF_8),
                        MediaType.get("application/json")))
                .build();
    }

    /**
     * True only for a create-post text mutation: GraphQL CreateTweet /
     * CreateNoteTweet (operation segment in the path, or operationName /
     * tweet_text in a capped body for generic GraphQL paths) and the
     * legacy POST statuses/update. Whitelist by construction, so like /
     * repost / DM / delete / scheduled-post requests are never held.
     * Media uploads are excluded (multipart, upload paths, large bodies);
     * a post with already-uploaded media still goes through CreateTweet
     * with a small JSON body and is held like a text post. The relay
     * prefix in the path does not matter: matching is on path segments,
     * never on the host, and headers are not touched.
     */
    private static boolean isCreatePostRequest(Request request) {
        try {
            if (request == null || !"POST".equalsIgnoreCase(request.method())) return false;
            RequestBody body = request.body();
            if (body == null) return false;
            MediaType contentType = body.contentType();
            if (contentType != null && contentType.toString().toLowerCase(Locale.ROOT).startsWith("multipart/")) {
                return false;
            }
            long length = body.contentLength();
            if (length > MAX_UNDO_BODY_BYTES) return false;
            String path = request.url().encodedPath().toLowerCase(Locale.ROOT);
            if (path.contains("media/upload") || path.contains("/upload/")) return false;
            if (path.contains("statuses/update")) return true;
            if (!path.contains("/graphql/")) return false;
            String lastSegment = path.substring(path.lastIndexOf('/') + 1);
            if (lastSegment.equals("createtweet") || lastSegment.equals("createnotetweet")
                    || lastSegment.startsWith("createtweet")) {
                return true;
            }
            // Generic GraphQL path (query id only): confirm from the body,
            // capped by readBodyCapped so large bodies are never inspected.
            // Stub OkHttp has no isOneShot/isDuplex; readBodyCapped only
            // inspects small known-length bodies, and X GraphQL JSON bodies
            // are repeatable in practice.
            if (length < 0) return false;
            String text = readBodyCapped(request);
            if (text == null) return false;
            String lowerBody = text.toLowerCase(Locale.ROOT);
            java.util.regex.Matcher operation = OPERATION_NAME_PATTERN.matcher(lowerBody);
            if (operation.find()) {
                String name = operation.group(1);
                return "createtweet".equals(name) || "createnotetweet".equals(name);
            }
            return lowerBody.contains("\"tweet_text\"");
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ================= F: DM ghost =================

    /**
     * For the DM screen-capture hook: true means the coordinator should
     * swallow the screenshot-detection callback (do not report it).
     * This only suppresses detection reporting; it never saves vanishing
     * or deleted messages behind the other party's back.
     */
    public static boolean blockScreenCaptureCallback() {
        return isDmGhostEnabled();
    }

    private static final class MegaLocalInterceptor implements Interceptor {
        @Override
        public Response intercept(Chain chain) throws java.io.IOException {
            Request request = chain.request();
            try {
                String url = urlString(request);
                String lowerUrl = url.toLowerCase(Locale.ROOT);

                if (isVisibilityAnalyticsEnabled() && lowerUrl.contains("impression")) {
                    recordImpressionFromUrl(url);
                }

                if (isDmGhostEnabled() && isMarkReadRequest(request, lowerUrl)) {
                    return syntheticOk(request);
                }
            } catch (Throwable ignored) {
                // Never break traffic because of a local feature.
            }
            // E: hold create-post requests for the undo window. Toggle OFF
            // (delay 0) is a strict no-op: no body inspection, no surfaces,
            // the original request proceeds untouched. Holding happens
            // before the relay interceptor rewrites the host, so auth and
            // relay headers are added afterwards exactly as usual.
            try {
                long delayMs = undoDelayMs();
                if (delayMs > 0L && isCreatePostRequest(request)) {
                    if (holdForUndo(delayMs)) {
                        return cancelledPostResponse(request);
                    }
                }
            } catch (Throwable ignored) {
                // Fail-open: a held post must never be lost to a bug here.
            }
            return chain.proceed(request);
        }
    }

    private static String urlString(Request request) {
        try {
            if (request == null || request.url() == null) return "";
            StringBuilder sb = new StringBuilder();
            sb.append(request.url().host());
            sb.append(request.url().encodedPath());
            String query = request.url().encodedQuery();
            if (query != null) sb.append('?').append(query);
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean isMarkReadRequest(Request request, String lowerUrl) {
        try {
            if (lowerUrl.contains("dm_mark_read") || lowerUrl.contains("mark_read")) return true;
            boolean dmContext = lowerUrl.contains("dm") || lowerUrl.contains("chat")
                    || lowerUrl.contains("conversation") || lowerUrl.contains("xchat");
            if (dmContext && lowerUrl.contains("seen")) return true;
            if (!dmContext && !lowerUrl.contains("graphql")) return false;
            String body = readBodyCapped(request);
            if (body == null) return false;
            String lowerBody = body.toLowerCase(Locale.ROOT);
            if (lowerBody.contains("dm_mark_read") || lowerBody.contains("mark_read")) return true;
            return dmContext && lowerBody.contains("seen");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String readBodyCapped(Request request) {
        try {
            RequestBody body = request.body();
            if (body == null) return null;
            long length = body.contentLength();
            if (length < 0 || length > MAX_BODY_INSPECT) return null;
            Buffer buffer = new Buffer();
            body.writeTo(buffer);
            String text = buffer.readUtf8();
            return text == null || text.length() > MAX_BODY_INSPECT
                    ? (text == null ? null : text.substring(0, MAX_BODY_INSPECT))
                    : text;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Response syntheticOk(Request request) {
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(
                        "{}".getBytes(StandardCharsets.UTF_8),
                        MediaType.get("application/json")))
                .build();
    }

    // ================= H: copy post text =================

    public static void copyText(Context context, String text) {
        try {
            if (!isCopyTextEnabled() || text == null || text.isEmpty()) return;
            Context ctx = context != null ? context : Utils.getContext();
            if (ctx == null) return;
            String value = text.length() > 100_000 ? text.substring(0, 100_000) : text;
            ClipboardManager clipboard =
                    (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null) return;
            clipboard.setPrimaryClip(ClipData.newPlainText("post", value));
            toast(ctx, "Teks disalin");
        } catch (Throwable ignored) { }
    }

    public static void copyText(String text) {
        copyText(null, text);
    }

    private static void toast(Context context, String message) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Utils.showToastShort(message);
                } catch (Throwable ignored) {
                    try {
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignoredAgain) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    // ================= I: hide public metrics =================

    private static final Pattern METRIC_PATTERN = Pattern.compile(
            "\\b\\d[\\d.,]*\\s*[KMB]?\\s*(views?|likes?|reposts?|retweets?|replies|bookmarks?|tayangan|suka|balasan)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /**
     * Strip labelled view/like/repost counts from a UI string, e.g.
     * "1.2K views · 34 likes" becomes "". Returns the input unchanged
     * when I is off. Bare numbers without a metric label are kept, so
     * post text is not mangled if a hook passes the wrong string.
     */
    public static String hideMetrics(String text) {
        try {
            if (text == null || !isHideMetricsEnabled()) return text;
            String cleaned = METRIC_PATTERN.matcher(text).replaceAll("");
            cleaned = cleaned.replaceAll("\\s*·\\s*(·\\s*)+", " · ");
            cleaned = cleaned.replaceAll("^\\s*·\\s*|\\s*·\\s*$", "");
            cleaned = cleaned.replaceAll("\\s{2,}", " ").trim();
            return cleaned;
        } catch (Throwable ignored) {
            return text;
        }
    }

    /**
     * I (real hook): strip the metric counts from a post's inline action
     * entries. Called from {@code InlineActionFilter.filter(...)}, which the
     * Customize-inline-actions patch injects into X's inline-action state
     * builder, so this runs on every rendered post action bar.
     *
     * <p>Model facts (RE of X 12.53 dex, {@code InlineActionEntry} =
     * {@code Lcom/x/models/n4;}): fields are {@code (actionType, count: Long,
     * isEnabled: boolean)} with a public
     * {@code <init>(PostActionType, Long, boolean)} constructor, and the
     * renderer formats a count label only when {@code count != null}
     * (null label otherwise; count 0 would render "0"). So each counted
     * entry is replaced by a copy with {@code count = null} — reply /
     * repost / like / bookmark icons stay, their numbers disappear — and
     * the {@code ViewCount} entry (whose whole purpose is the view metric)
     * is removed entirely. Field/constructor names are obfuscated per
     * release, so the copy is built generically by field/constructor types
     * via reflection, cached per entry class. Any entry whose shape does
     * not match is kept as-is; a total failure returns the original list,
     * so the action bar can never be broken by this transform.
     */
    public static List<?> stripInlineMetrics(List<?> actions) {
        return stripInlineMetrics(actions, isHideMetricsEnabled());
    }

    static List<?> stripInlineMetrics(List<?> actions, boolean enabled) {
        if (!enabled || actions == null || actions.isEmpty()) return actions;
        try {
            List<Object> result = null;
            int index = 0;
            for (Object action : actions) {
                Object stripped = stripInlineMetricEntry(action);
                if (stripped != action) {
                    if (result == null) {
                        result = new ArrayList<>(actions.size());
                        result.addAll(actions.subList(0, index));
                    }
                    if (stripped != null) result.add(stripped);
                } else if (result != null) {
                    result.add(action);
                }
                index++;
            }
            return result == null ? actions : result;
        } catch (Throwable ignored) {
            return actions;
        }
    }

    /** Returns the entry to keep, a count-less copy, or null to drop it. */
    private static Object stripInlineMetricEntry(Object action) {
        if (action == null) return null;
        try {
            InlineEntryPlan plan = inlineEntryPlan(action.getClass());
            if (plan == null) return action;
            Object actionType = plan.actionTypeField.get(action);
            if (actionType instanceof Enum<?> enumType
                    && "ViewCount".equals(enumType.name())) {
                return null;
            }
            if (plan.countField.get(action) == null) return action;
            return plan.constructor.newInstance(
                    actionType, null, plan.enabledField.getBoolean(action));
        } catch (Throwable ignored) {
            return action;
        }
    }

    private static final class InlineEntryPlan {
        final Constructor<?> constructor;
        final Field actionTypeField;
        final Field countField;
        final Field enabledField;

        InlineEntryPlan(Constructor<?> constructor, Field actionTypeField,
                        Field countField, Field enabledField) {
            this.constructor = constructor;
            this.actionTypeField = actionTypeField;
            this.countField = countField;
            this.enabledField = enabledField;
        }
    }

    // Null value = shape does not match; cached so the hot render path does
    // not re-reflect on every post.
    private static final ConcurrentHashMap<Class<?>, InlineEntryPlan> INLINE_ENTRY_PLANS =
            new ConcurrentHashMap<>();
    private static final java.util.Set<Class<?>> INLINE_ENTRY_PLAN_MISSES =
            ConcurrentHashMap.newKeySet();

    private static InlineEntryPlan inlineEntryPlan(Class<?> entryClass) {
        InlineEntryPlan cached = INLINE_ENTRY_PLANS.get(entryClass);
        if (cached != null) return cached;
        if (INLINE_ENTRY_PLAN_MISSES.contains(entryClass)) return null;
        InlineEntryPlan plan = resolveInlineEntryPlan(entryClass);
        if (plan == null) {
            INLINE_ENTRY_PLAN_MISSES.add(entryClass);
        } else {
            INLINE_ENTRY_PLANS.put(entryClass, plan);
        }
        return plan;
    }

    private static InlineEntryPlan resolveInlineEntryPlan(Class<?> entryClass) {
        try {
            Constructor<?> constructor = null;
            for (Constructor<?> candidate : entryClass.getDeclaredConstructors()) {
                Class<?>[] params = candidate.getParameterTypes();
                if (params.length == 3
                        && params[0].isEnum()
                        && params[1] == Long.class
                        && params[2] == boolean.class) {
                    if (constructor != null) return null;
                    constructor = candidate;
                }
            }
            if (constructor == null) return null;
            Class<?> actionType = constructor.getParameterTypes()[0];
            Field actionTypeField = null;
            Field countField = null;
            Field enabledField = null;
            for (Field field : entryClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                if (field.getType() == actionType) {
                    if (actionTypeField != null) return null;
                    actionTypeField = field;
                } else if (field.getType() == Long.class) {
                    if (countField != null) return null;
                    countField = field;
                } else if (field.getType() == boolean.class) {
                    if (enabledField != null) return null;
                    enabledField = field;
                } else {
                    return null;
                }
            }
            if (actionTypeField == null || countField == null || enabledField == null) {
                return null;
            }
            constructor.setAccessible(true);
            actionTypeField.setAccessible(true);
            countField.setAccessible(true);
            enabledField.setAccessible(true);
            return new InlineEntryPlan(constructor, actionTypeField, countField, enabledField);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ================= X: thread splitter + local scheduled drafts =================
    // Drafts are a local queue only. Nothing here posts automatically;
    // execution stays manual (or a future WorkManager hook outside this
    // class) so this can never become a spam cannon.

    /**
     * Split long text into numbered thread parts of at most {@code maxChars}
     * (default 280 when {@code maxChars} is not sane), breaking on word
     * boundaries and hard-splitting over-long words. A single part is
     * returned unnumbered.
     */
    public static List<String> splitThread(String text, int maxChars) {
        List<String> parts = new ArrayList<>();
        try {
            if (text == null || text.trim().isEmpty()) return parts;
            int max = maxChars >= 20 ? maxChars : 280;
            String trimmed = text.trim();
            if (trimmed.length() <= max) {
                parts.add(trimmed);
                return parts;
            }
            // Reserve room for the " (i/n)" suffix; redo once if the part
            // count gains a digit and the reservation grows.
            int reserve = 8;
            for (int attempt = 0; attempt < 3; attempt++) {
                parts = wrapWords(trimmed, Math.max(10, max - reserve));
                int needed = (" (" + parts.size() + "/" + parts.size() + ")").length();
                if (needed <= reserve) break;
                reserve = needed;
            }
            List<String> numbered = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                numbered.add(parts.get(i) + " (" + (i + 1) + "/" + parts.size() + ")");
            }
            return numbered;
        } catch (Throwable ignored) {
            if (parts.isEmpty() && text != null && !text.trim().isEmpty()) parts.add(text.trim());
            return parts;
        }
    }

    private static List<String> wrapWords(String text, int budget) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String word : text.split("\\s+")) {
            String remaining = word;
            while (remaining.length() > budget) {
                if (current.length() > 0) {
                    parts.add(current.toString());
                    current.setLength(0);
                }
                parts.add(remaining.substring(0, budget));
                remaining = remaining.substring(budget);
            }
            if (current.length() == 0) {
                current.append(remaining);
            } else if (current.length() + 1 + remaining.length() <= budget) {
                current.append(' ').append(remaining);
            } else {
                parts.add(current.toString());
                current.setLength(0);
                current.append(remaining);
            }
        }
        if (current.length() > 0) parts.add(current.toString());
        return parts;
    }

    /** A locally queued draft. Execution is manual; see class note for X. */
    public static final class ScheduledDraft {
        public final String id;
        public final String text;
        public final long scheduledAtMs;

        ScheduledDraft(String id, String text, long scheduledAtMs) {
            this.id = id;
            this.text = text;
            this.scheduledAtMs = scheduledAtMs;
        }

        public List<String> threadParts(int maxChars) {
            return splitThread(text, maxChars);
        }

        @Override
        public String toString() {
            String preview = text == null ? "" : text.replace('\n', ' ').trim();
            if (preview.length() > 80) preview = preview.substring(0, 80) + "...";
            return id + ": " + preview;
        }
    }

    private static final String KEY_DRAFTS = "mega_scheduled_drafts";

    /** Queue a draft locally. Returns its id, or null when rejected/full. */
    public static String saveScheduledDraft(String text, long scheduledAtMs) {
        try {
            if (text == null || text.trim().isEmpty()) return null;
            String value = text.length() > MAX_DRAFT_LENGTH
                    ? text.substring(0, MAX_DRAFT_LENGTH) : text;
            synchronized (LOCK) {
                JSONArray array = draftsArrayLocked();
                if (array.length() >= MAX_DRAFTS) return null;
                String id = UUID.randomUUID().toString();
                JSONObject draft = new JSONObject();
                draft.put("id", id);
                draft.put("text", value);
                draft.put("when", scheduledAtMs);
                array.put(draft);
                putPrefString(KEY_DRAFTS, array.toString());
                return id;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static List<ScheduledDraft> listScheduledDrafts() {
        List<ScheduledDraft> drafts = new ArrayList<>();
        synchronized (LOCK) {
            try {
                JSONArray array = draftsArrayLocked();
                for (int i = 0; i < array.length(); i++) {
                    JSONObject draft = array.optJSONObject(i);
                    if (draft == null) continue;
                    drafts.add(new ScheduledDraft(
                            draft.optString("id", ""),
                            draft.optString("text", ""),
                            draft.optLong("when", 0L)));
                }
            } catch (Throwable ignored) { }
        }
        drafts.sort((a, b) -> Long.compare(a.scheduledAtMs, b.scheduledAtMs));
        return drafts;
    }

    /** Drafts whose time has come, for manual execution by the user/coordinator. */
    public static List<ScheduledDraft> dueScheduledDrafts(long nowMs) {
        List<ScheduledDraft> due = new ArrayList<>();
        for (ScheduledDraft draft : listScheduledDrafts()) {
            if (draft.scheduledAtMs <= nowMs) due.add(draft);
        }
        return due;
    }

    public static boolean deleteScheduledDraft(String id) {
        if (id == null || id.isEmpty()) return false;
        synchronized (LOCK) {
            try {
                JSONArray array = draftsArrayLocked();
                JSONArray kept = new JSONArray();
                boolean removed = false;
                for (int i = 0; i < array.length(); i++) {
                    JSONObject draft = array.optJSONObject(i);
                    if (draft != null && id.equals(draft.optString("id", ""))) {
                        removed = true;
                    } else if (draft != null) {
                        kept.put(draft);
                    }
                }
                if (removed) putPrefString(KEY_DRAFTS, kept.toString());
                return removed;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static JSONArray draftsArrayLocked() {
        try {
            return new JSONArray(prefString(KEY_DRAFTS, "[]"));
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    // ================= Z: local visibility analytics (own posts) =================
    // Indication only: the server does not expose shadowban status, so
    // this report can never prove a post is suppressed. It only counts
    // impression sightings recorded locally for the user's own posts.

    private static final String KEY_ANALYTICS = "mega_own_impressions";
    private static final Pattern IMPRESSION_ID_PATTERN =
            Pattern.compile("(?:tweet_id|post_id|status_id)[=/](\\d{5,25})");

    public static void recordOwnImpression(String postId) {
        recordOwnImpression(postId, System.currentTimeMillis());
    }

    public static void recordOwnImpression(String postId, long timestampMs) {
        try {
            if (!isVisibilityAnalyticsEnabled()) return;
            if (postId == null || postId.isEmpty() || postId.length() > 64) return;
            synchronized (LOCK) {
                JSONObject root = analyticsObjectLocked();
                JSONObject entry = root.optJSONObject(postId);
                if (entry == null) {
                    if (root.length() >= MAX_ANALYTICS_IDS) evictOldestAnalyticsLocked(root);
                    entry = new JSONObject();
                    entry.put("count", 0);
                    entry.put("first", timestampMs);
                }
                entry.put("count", entry.optLong("count", 0L) + 1L);
                entry.put("last", timestampMs);
                root.put(postId, entry);
                putPrefString(KEY_ANALYTICS, root.toString());
            }
        } catch (Throwable ignored) { }
    }

    private static void recordImpressionFromUrl(String url) {
        try {
            java.util.regex.Matcher matcher = IMPRESSION_ID_PATTERN.matcher(url);
            if (matcher.find()) recordOwnImpression(matcher.group(1));
        } catch (Throwable ignored) { }
    }

    private static JSONObject analyticsObjectLocked() {
        try {
            return new JSONObject(prefString(KEY_ANALYTICS, "{}"));
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void evictOldestAnalyticsLocked(JSONObject root) {
        try {
            String oldestKey = null;
            long oldestLast = Long.MAX_VALUE;
            java.util.Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject entry = root.optJSONObject(key);
                long last = entry == null ? 0L : entry.optLong("last", 0L);
                if (last < oldestLast) {
                    oldestLast = last;
                    oldestKey = key;
                }
            }
            if (oldestKey != null) root.remove(oldestKey);
        } catch (Throwable ignored) { }
    }

    public static long ownImpressionCount(String postId) {
        if (postId == null) return 0L;
        synchronized (LOCK) {
            try {
                JSONObject entry = analyticsObjectLocked().optJSONObject(postId);
                return entry == null ? 0L : entry.optLong("count", 0L);
            } catch (Throwable ignored) {
                return 0L;
            }
        }
    }

    /** Human-readable local report. Indication only, never proof of a shadowban. */
    public static String visibilityReport() {
        StringBuilder report = new StringBuilder();
        report.append("Analitik lokal (indikasi saja, bukan bukti shadowban):\n");
        synchronized (LOCK) {
            try {
                JSONObject root = analyticsObjectLocked();
                List<String[]> rows = new ArrayList<>();
                java.util.Iterator<String> keys = root.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    JSONObject entry = root.optJSONObject(key);
                    if (entry == null) continue;
                    rows.add(new String[]{key,
                            Long.toString(entry.optLong("count", 0L)),
                            Long.toString(entry.optLong("last", 0L))});
                }
                if (rows.isEmpty()) {
                    report.append("Belum ada impressions post sendiri yang tercatat lokal.");
                    return report.toString();
                }
                rows.sort((a, b) -> Long.compare(Long.parseLong(b[1]), Long.parseLong(a[1])));
                for (String[] row : rows) {
                    report.append("post ").append(row[0])
                            .append(": ").append(row[1]).append(" impressions lokal, terakhir ")
                            .append(new java.util.Date(Long.parseLong(row[2]))).append('\n');
                }
            } catch (Throwable ignored) {
                report.append("Data analitik lokal tidak terbaca.");
            }
        }
        return report.toString();
    }

    // ================= AC: encrypted local backup / restore =================
    // Export covers mega settings + drafts + seen ids + regex/mute filter.
    // AES-256-GCM with a PBKDF2-HMAC-SHA256 key from the user's password.
    // The file contains personal data; the password is never stored.

    private static final int PBKDF2_ITERATIONS = 120_000;
    private static final String BACKUP_FILE_NAME = "mega-local-backup.json";
    private static final String[] ALL_SETTING_IDS = {
            SETTING_HIDE_SEEN, SETTING_PIP_AUDIO_ONLY, SETTING_UNDO_DELAY,
            SETTING_DM_GHOST, SETTING_COPY_TEXT, SETTING_HIDE_METRICS,
            SETTING_SCHEDULER_SPLITTER, SETTING_REGEX_FILTER,
            SETTING_VISIBILITY_ANALYTICS, SETTING_LOCAL_BACKUP,
            SETTING_MULTI_ACCOUNT_VAULT,
    };
    private static final boolean[] ALL_SETTING_DEFAULTS = {
            false, false, false, false, true, false,
            false, false, false, false, false,
    };

    /** Write an encrypted backup into filesDir. Returns the file, or null on failure. */
    public static File exportBackup(char[] password) {
        try {
            if (password == null || password.length < 8) return null;
            Context context = Utils.getContext();
            if (context == null) return null;

            JSONObject plain = new JSONObject();
            plain.put("version", 1);
            plain.put("exported_at", System.currentTimeMillis());
            JSONObject settings = new JSONObject();
            for (int i = 0; i < ALL_SETTING_IDS.length; i++) {
                settings.put(ALL_SETTING_IDS[i], enabled(ALL_SETTING_IDS[i], ALL_SETTING_DEFAULTS[i]));
            }
            plain.put("settings", settings);
            plain.put("regex_patterns", getRegexPatterns());
            plain.put("mute_list", getMuteList());
            plain.put("undo_delay_ms", undoDelayMs());
            synchronized (LOCK) {
                plain.put("drafts", draftsArrayLocked());
                JSONArray seen = new JSONArray();
                for (String id : seenSetLocked()) seen.put(id);
                plain.put("seen", seen);
            }

            SecureRandom random = new SecureRandom();
            byte[] salt = new byte[16];
            byte[] iv = new byte[12];
            random.nextBytes(salt);
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt),
                    new GCMParameterSpec(128, iv));
            byte[] ciphertext = cipher.doFinal(plain.toString().getBytes(StandardCharsets.UTF_8));

            JSONObject envelope = new JSONObject();
            envelope.put("magic", "mega-local-backup");
            envelope.put("version", 1);
            envelope.put("kdf", "PBKDF2WithHmacSHA256");
            envelope.put("iterations", PBKDF2_ITERATIONS);
            envelope.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
            envelope.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
            envelope.put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP));

            File file = new File(context.getFilesDir(), BACKUP_FILE_NAME);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
            }
            return file;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Restore a backup written by {@link #exportBackup(char[])}. */
    public static boolean importBackup(File file, char[] password) {
        try {
            if (file == null || password == null || password.length < 8) return false;
            if (!file.isFile() || file.length() <= 0 || file.length() > MAX_BACKUP_BYTES) return false;
            byte[] raw = new byte[(int) file.length()];
            try (FileInputStream in = new FileInputStream(file)) {
                int offset = 0;
                while (offset < raw.length) {
                    int read = in.read(raw, offset, raw.length - offset);
                    if (read < 0) break;
                    offset += read;
                }
                if (offset != raw.length) return false;
            }
            JSONObject envelope = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            if (!"mega-local-backup".equals(envelope.optString("magic", ""))) return false;
            byte[] salt = Base64.decode(envelope.getString("salt"), Base64.NO_WRAP);
            byte[] iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP);
            byte[] ciphertext = Base64.decode(envelope.getString("ciphertext"), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt),
                    new GCMParameterSpec(128, iv));
            JSONObject plain = new JSONObject(
                    new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8));
            if (plain.optInt("version", 0) != 1) return false;

            JSONObject settings = plain.optJSONObject("settings");
            if (settings != null) {
                for (String id : ALL_SETTING_IDS) {
                    if (!settings.has(id)) continue;
                    try {
                        Object setting = SettingsRegistry.settingOrNull(id);
                        if (setting instanceof BooleanSetting booleanSetting) {
                            booleanSetting.save(settings.optBoolean(id, false));
                        }
                    } catch (Throwable ignored) { }
                }
            }
            setRegexPatterns(plain.optString("regex_patterns", ""));
            setMuteList(plain.optString("mute_list", ""));
            setUndoDelayMs(plain.optLong("undo_delay_ms", DEFAULT_UNDO_DELAY_MS));
            synchronized (LOCK) {
                JSONArray drafts = plain.optJSONArray("drafts");
                if (drafts != null) {
                    JSONArray kept = new JSONArray();
                    for (int i = 0; i < drafts.length() && kept.length() < MAX_DRAFTS; i++) {
                        JSONObject draft = drafts.optJSONObject(i);
                        if (draft == null) continue;
                        String text = draft.optString("text", "");
                        if (text.isEmpty()) continue;
                        JSONObject copy = new JSONObject();
                        copy.put("id", draft.optString("id", UUID.randomUUID().toString()));
                        copy.put("text", text.length() > MAX_DRAFT_LENGTH
                                ? text.substring(0, MAX_DRAFT_LENGTH) : text);
                        copy.put("when", draft.optLong("when", 0L));
                        kept.put(copy);
                    }
                    putPrefString(KEY_DRAFTS, kept.toString());
                }
                JSONArray seen = plain.optJSONArray("seen");
                if (seen != null) {
                    LinkedHashSet<String> seenSet = seenSetLocked();
                    seenSet.clear();
                    for (int i = 0; i < seen.length() && seenSet.size() < MAX_SEEN; i++) {
                        String id = seen.optString(i, "");
                        if (!id.isEmpty() && id.length() <= 64) seenSet.add(id);
                    }
                    persistSeenLocked();
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static SecretKey deriveKey(char[] password, byte[] salt) throws Exception {
        SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] keyBytes = factory.generateSecret(
                new PBEKeySpec(password, salt, PBKDF2_ITERATIONS, 256)).getEncoded();
        return new SecretKeySpec(keyBytes, "AES");
    }

    // ================= T: multi-account profile vault (metadata only) =================
    // WARNING (ToS): multiple accounts used to evade enforcement can
    // violate X's Terms of Service; only for the user's own legitimate
    // accounts, safety not promised. Stores label + Swiss city profile
    // (coordinates/operator) encrypted with an Android KeyStore key.
    // NEVER stores cookies, passwords, or session tokens, and does not
    // switch sessions — login stays with X itself.

    private static final String KEY_VAULT_BLOB = "mega_vault_blob";
    private static final String VAULT_KEY_ALIAS = "mega_local_vault";
    private static final Map<String, double[]> SWISS_CITIES = new LinkedHashMap<>();
    static {
        SWISS_CITIES.put("Zurich", new double[]{47.3769, 8.5417});
        SWISS_CITIES.put("Bern", new double[]{46.9480, 7.4474});
        SWISS_CITIES.put("Geneve", new double[]{46.2044, 6.1432});
        SWISS_CITIES.put("Lugano", new double[]{46.0037, 8.9511});
    }

    /** Non-secret account profile metadata. No cookie/password/session fields exist. */
    public static final class AccountProfile {
        public final String label;
        public final String city;
        public final double latitude;
        public final double longitude;
        public final String operator;

        AccountProfile(String label, String city, double latitude, double longitude, String operator) {
            this.label = label;
            this.city = city;
            this.latitude = latitude;
            this.longitude = longitude;
            this.operator = operator;
        }

        @Override
        public String toString() {
            return label + " (" + city + ", " + operator + ")";
        }
    }

    public static Set<String> swissCities() {
        return Collections.unmodifiableSet(SWISS_CITIES.keySet());
    }

    public static boolean saveAccountProfile(String label, String city) {
        return saveAccountProfile(label, city, null, null, "");
    }

    /**
     * Save/update a profile by label. City must be Zurich, Bern, Geneve or
     * Lugano; coordinates default to the city centre when not supplied.
     */
    public static boolean saveAccountProfile(
            String label, String city, Double latitude, Double longitude, String operator) {
        try {
            if (!isMultiAccountVaultEnabled()) return false;
            if (label == null || label.trim().isEmpty() || label.trim().length() > 64) return false;
            double[] centre = city == null ? null : SWISS_CITIES.get(city.trim());
            if (centre == null) return false;
            double lat = latitude == null ? centre[0] : latitude;
            double lon = longitude == null ? centre[1] : longitude;
            if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return false;
            String cleanOperator = operator == null ? "" : operator.trim();
            if (cleanOperator.length() > 64) cleanOperator = cleanOperator.substring(0, 64);

            synchronized (LOCK) {
                List<AccountProfile> profiles = readProfilesLocked();
                profiles.removeIf(p -> p.label.equals(label.trim()));
                if (profiles.size() >= MAX_PROFILES) return false;
                profiles.add(new AccountProfile(
                        label.trim(), city.trim(), lat, lon, cleanOperator));
                return writeProfilesLocked(profiles);
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static List<AccountProfile> listAccountProfiles() {
        synchronized (LOCK) {
            try {
                return readProfilesLocked();
            } catch (Throwable ignored) {
                return new ArrayList<>();
            }
        }
    }

    public static boolean deleteAccountProfile(String label) {
        if (label == null || label.trim().isEmpty()) return false;
        synchronized (LOCK) {
            try {
                List<AccountProfile> profiles = readProfilesLocked();
                boolean removed = profiles.removeIf(p -> p.label.equals(label.trim()));
                return removed && writeProfilesLocked(profiles);
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static List<AccountProfile> readProfilesLocked() throws Exception {
        List<AccountProfile> profiles = new ArrayList<>();
        String blob = prefString(KEY_VAULT_BLOB, "");
        if (blob.isEmpty()) return profiles;
        String[] parts = blob.split(":", 2);
        if (parts.length != 2) return profiles;
        byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
        byte[] ciphertext = Base64.decode(parts[1], Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, vaultKey(), new GCMParameterSpec(128, iv));
        JSONArray array = new JSONArray(
                new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8));
        for (int i = 0; i < array.length() && profiles.size() < MAX_PROFILES; i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            profiles.add(new AccountProfile(
                    item.optString("label", ""),
                    item.optString("city", ""),
                    item.optDouble("lat", 0.0),
                    item.optDouble("lon", 0.0),
                    item.optString("operator", "")));
        }
        return profiles;
    }

    private static boolean writeProfilesLocked(List<AccountProfile> profiles) {
        try {
            JSONArray array = new JSONArray();
            for (AccountProfile profile : profiles) {
                JSONObject item = new JSONObject();
                item.put("label", profile.label);
                item.put("city", profile.city);
                item.put("lat", profile.latitude);
                item.put("lon", profile.longitude);
                item.put("operator", profile.operator);
                array.put(item);
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, vaultKey());
            byte[] iv = cipher.getIV();
            byte[] ciphertext = cipher.doFinal(array.toString().getBytes(StandardCharsets.UTF_8));
            putPrefString(KEY_VAULT_BLOB,
                    Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
                            + Base64.encodeToString(ciphertext, Base64.NO_WRAP));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static SecretKey vaultKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        java.security.Key existing = keyStore.getKey(VAULT_KEY_ALIAS, null);
        if (existing instanceof SecretKey secretKey) return secretKey;
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                VAULT_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }
}
