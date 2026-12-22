/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.featureswitches.FeatureSwitchStore;
import app.morphe.extension.shared.Utils;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;

/**
 * Batch A: "Hemat Kuota" (data saver) menu. Everything defaults OFF.
 *
 * <p>One application interceptor, installed by {@link MegaFeatures} BEFORE
 * {@code SwissRelayAllHostsInterceptor} (which stays the last application
 * interceptor, after X auth), so every rewrite/block below sees the real X
 * host and the relay then carries the already-shrunk request. Nothing here
 * touches the worker, the relay mode, or any server gate.
 *
 * <p>How each item actually saves bytes:
 * <ul>
 *   <li><b>Video cap 240/360/480/720</b> — two hooks. (1) JSON/text API
 *       responses are rewritten: every {@code video.twimg.com} variant URL
 *       whose short side exceeds the cap is replaced, inside the payload
 *       itself, with the largest variant of the same video at or below the
 *       cap (variants are grouped by the id in the URL path, so the app
 *       itself then requests the small file). (2) A direct media request for
 *       an over-cap variant is rewritten to the best known variant learned
 *       from earlier payloads; HLS master playlists have over-cap
 *       {@code EXT-X-STREAM-INF} entries removed so ABR cannot climb back
 *       up. An over-cap variant that was never seen in a payload and is not
 *       HLS is let through (fail-open) rather than breaking playback.</li>
 *   <li><b>Audio-only video</b> — same machinery pinned to the smallest
 *       known variant / lowest HLS entry. X serves no audio-only mp4
 *       variant in the timeline payload, so this is the smallest video
 *       rendition (audio intact), not a true audio track.</li>
 *   <li><b>Image cap</b> — {@code pbs.twimg.com} {@code name=} parameter
 *       (and legacy {@code :large}/{@code :orig} suffix) downgraded to
 *       small/medium/large, both in JSON payloads and on the image request
 *       itself.</li>
 *   <li><b>No autoplay + no prefetch</b> — feature-switch presets verified
 *       present in the X 12.53 dex (autoplay suppression on, timeline/media
 *       prefetch off; needs restart) plus an interceptor block for requests
 *       explicitly marked {@code Purpose: prefetch}.</li>
 *   <li><b>Text-only + daily budget</b> — media hosts (including a relayed
 *       media target) answered with a synthetic 204, either from the toggle
 *       or automatically once today's metered bytes reach the budget.</li>
 *   <li><b>Meter</b> — response bytes counted per effective host (relay
 *       target host when relayed) in this interceptor; report + reset
 *       action. Content-Length is used when present (wire size), otherwise
 *       bytes are counted as the app reads the body.</li>
 *   <li><b>Download smallest variant</b> — read by
 *       {@code InlineDownloadButton.autoSelectedOption}; long-press still
 *       opens the manual resolution chooser.</li>
 *   <li><b>Block telemetry/media hosts</b> — ads/analytics/widget hosts and
 *       the {@code /jot/} client-logging path answered 204. This is in
 *       addition to (not a replacement for) MegaPrivacy's tracking lists.</li>
 * </ul>
 *
 * <p>All failures fail open: any error returns the original request/response.
 */
public final class MegaQuota {
    private MegaQuota() { }

    // ------------------------------------------------------------- settings

    public static final String SETTING_AUDIO_ONLY = "newx.quota.audio_only";
    public static final String SETTING_NO_AUTOPLAY_PREFETCH = "newx.quota.no_autoplay_prefetch";
    public static final String SETTING_TEXT_ONLY = "newx.quota.text_only";
    public static final String SETTING_METER = "newx.quota.meter";
    public static final String SETTING_DOWNLOAD_SMALLEST = "newx.quota.download_smallest";
    public static final String SETTING_BLOCK_TELEMETRY = "newx.quota.block_telemetry_media";

    private static final String PREFS = "piko_mega_quota";
    private static final String KEY_VIDEO_CAP = "video_cap";          // 0=off, else short side
    private static final String KEY_IMAGE_CAP = "image_cap";          // "", small, medium, large
    private static final String KEY_BUDGET_MB = "daily_budget_mb";    // 0=off
    private static final String KEY_DAY = "meter_day";
    private static final String KEY_TODAY_BYTES = "meter_today_bytes";
    private static final String KEY_HOST_BYTES = "meter_host_bytes";  // host=bytes;host=bytes

    private static final String RELAY_HOST = "x-relay-ch.goldss1.workers.dev";
    private static final long MAX_REWRITE_BYTES = 4L * 1024 * 1024;
    private static final int MAX_LEARNED_VIDEOS = 2000;

    /** Extra hosts blocked by the quota telemetry toggle (suffix match). */
    private static final String[] BLOCKED_HOSTS = {
            "ads-twitter.com",
            "analytics.twitter.com",
            "platform.twitter.com",
            "syndication.twitter.com",
    };

    private static boolean setting(String id) {
        try {
            if (!SettingsRegistry.isLoaded()) return false;
            return SettingsRegistry.getBooleanOrDefault(id, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAudioOnlyEnabled() { return setting(SETTING_AUDIO_ONLY); }
    public static boolean isTextOnlyEnabled() { return setting(SETTING_TEXT_ONLY); }
    public static boolean isMeterEnabled() { return setting(SETTING_METER); }
    public static boolean isDownloadSmallestEnabled() { return setting(SETTING_DOWNLOAD_SMALLEST); }
    public static boolean isBlockTelemetryEnabled() { return setting(SETTING_BLOCK_TELEMETRY); }

    private static SharedPreferences prefs() {
        try {
            Context context = Utils.getContext();
            return context == null ? null
                    : context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static int videoCap() {
        SharedPreferences p = prefs();
        return p == null ? 0 : p.getInt(KEY_VIDEO_CAP, 0);
    }

    public static String imageCap() {
        SharedPreferences p = prefs();
        String value = p == null ? "" : p.getString(KEY_IMAGE_CAP, "");
        return value == null ? "" : value;
    }

    public static int dailyBudgetMb() {
        SharedPreferences p = prefs();
        return p == null ? 0 : p.getInt(KEY_BUDGET_MB, 0);
    }

    // ------------------------------------------------------------------ init

    private static volatile boolean flagsRegistered;

    /**
     * No-autoplay/no-prefetch flag presets. Every name was verified present
     * in the X 12.53 dex string dump; server rollout may already set some,
     * in which case the preset is a no-op. Registered once per process, so
     * the toggle needs an app restart (marked reboot in the patch).
     */
    public static void init() {
        if (flagsRegistered || !setting(SETTING_NO_AUTOPLAY_PREFETCH)) return;
        synchronized (MegaQuota.class) {
            if (flagsRegistered) return;
            flagsRegistered = true;
            // Autoplay suppression surfaces on.
            flag("x_android_timeline_home_autoplay_fling_suppression_enabled", true);
            flag("x_android_profile_timeline_autoplay_scroll_suppression_enabled", true);
            flag("x_android_search_timeline_autoplay_scroll_suppression_enabled", true);
            flag("x_android_startup_autoplay_held_until_refreshed_posts_enabled", true);
            flag("disable_video_autoplay", true);
            // Prefetch surfaces off.
            flag("android_media_playback_prefetch_xlite_incremental_enabled", false);
            flag("home_timeline_prefetch_urgent_while_scrolling_enabled", false);
            flag("x_lite_infra_image_timeline_prefetch_enabled", false);
            flag("android_webview_url_prefetch_enabled", false);
            flag("x_android_timeline_cold_start_prefetch_enabled", false);
            flag("xchat_prefetch_visible_conversations_enabled", false);
            flag("x_lite_notification_account_prefetch_enabled", false);
            flag("xchat_enable_video_autoplay", false);
        }
    }

    private static void flag(String name, boolean value) {
        try {
            FeatureSwitchStore.registerPatchOverride(name, value);
        } catch (Throwable ignored) {
            // Conflicting override from another patch/user wins.
        }
    }

    // ------------------------------------------------------- variant learning

    /** video id -> (short side -> variant URL), learned from API payloads. */
    private static final Map<String, Map<Integer, String>> LEARNED =
            new ConcurrentHashMap<>();

    private static final Pattern VIDEO_URL = Pattern.compile(
            "https?:(?:\\\\/|/){2}video\\.twimg\\.com(?:\\\\/|/)[^\"\\s<>]+");
    private static final Pattern PBS_URL = Pattern.compile(
            "https?:(?:\\\\/|/){2}pbs\\.twimg\\.com(?:\\\\/|/)[^\"\\s<>]+");
    private static final Pattern DIMENSIONS = Pattern.compile("/(\\d{2,4})x(\\d{2,4})/");
    private static final Pattern VIDEO_ID = Pattern.compile(
            "/(?:ext_tw_video|amplify_video|tweet_video)/([^/]+)/");

    /** Short side of the WxH segment in a variant URL, or 0 when absent. */
    static int variantShortSide(String url) {
        if (url == null) return 0;
        Matcher m = DIMENSIONS.matcher(url);
        if (!m.find()) return 0;
        try {
            return Math.min(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static String videoIdOf(String url) {
        if (url == null) return null;
        Matcher m = VIDEO_ID.matcher(url);
        return m.find() ? m.group(1) : null;
    }

    private static void learnVariant(String url) {
        String id = videoIdOf(url);
        int side = variantShortSide(url);
        if (id == null || side <= 0) return;
        if (LEARNED.size() > MAX_LEARNED_VIDEOS) LEARNED.clear();
        LEARNED.computeIfAbsent(id, k -> new ConcurrentHashMap<>()).put(side, url);
    }

    /**
     * Picks the variant URL to use: smallest for audio-only, otherwise the
     * largest at or below the cap, falling back to the smallest known when
     * every variant is above the cap. Null when nothing is known.
     */
    static String chooseVariant(Map<Integer, String> variants, int cap, boolean audioOnly) {
        if (variants == null || variants.isEmpty()) return null;
        TreeMap<Integer, String> sorted = new TreeMap<>(variants);
        if (audioOnly || cap <= 0) {
            return audioOnly ? sorted.firstEntry().getValue() : null;
        }
        Map.Entry<Integer, String> atOrBelow = sorted.floorEntry(cap);
        return atOrBelow != null ? atOrBelow.getValue() : sorted.firstEntry().getValue();
    }

    // ------------------------------------------------------------ image sizes

    static int imageRank(String name) {
        if (name == null) return 0;
        switch (name.toLowerCase(Locale.ROOT)) {
            case "thumb": return 1;
            case "small": return 2;
            case "medium": return 3;
            case "large": return 4;
            case "orig": return 5;
            default:
                Matcher m = Pattern.compile("(\\d+)x(\\d+)").matcher(name);
                if (m.matches()) {
                    int w = Integer.parseInt(m.group(1));
                    if (w <= 150) return 1;
                    if (w <= 360) return 2;
                    if (w <= 720) return 3;
                    if (w <= 1200) return 4;
                    return 6;
                }
                return 0;
        }
    }

    /** Downgrades a pbs.twimg.com URL's size to the cap; unchanged if already smaller. */
    static String downgradeImageUrl(String url, String capName) {
        if (url == null || capName == null || capName.isEmpty()) return url;
        int capRank = imageRank(capName);
        if (capRank <= 0) return url;
        // Query form: ?format=jpg&name=large (or name=4096x4096).
        Matcher query = Pattern.compile("([?&]name=)([^&#]+)").matcher(url);
        if (query.find()) {
            if (imageRank(query.group(2)) > capRank) {
                return url.substring(0, query.start(2)) + capName + url.substring(query.end(2));
            }
            return url;
        }
        // Legacy suffix form: .../media/AbC.jpg:orig
        Matcher suffix = Pattern.compile(":(thumb|small|medium|large|orig)(?=$|[?#])").matcher(url);
        if (suffix.find() && imageRank(suffix.group(1)) > capRank) {
            return url.substring(0, suffix.start(1)) + capName + url.substring(suffix.end(1));
        }
        return url;
    }

    // --------------------------------------------------------- payload rewrite

    /**
     * Rewrites media URLs inside a JSON/text payload. Handles both plain
     * ({@code https://...}) and JSON-escaped ({@code https:\/\/...}) forms
     * and preserves the escaping of each replaced URL. Also learns every
     * video variant it sees for later direct-request rewrites.
     */
    static String rewritePayload(String text, int cap, boolean audioOnly, String imageCapName) {
        if (text == null || text.isEmpty()) return text;
        String out = text;
        if (cap > 0 || audioOnly) {
            // First pass: group this payload's variants per video.
            Map<String, Map<Integer, String>> byVideo = new HashMap<>();
            Matcher finder = VIDEO_URL.matcher(out);
            while (finder.find()) {
                String raw = trimTail(finder.group());
                String url = raw.replace("\\/", "/");
                learnVariant(url);
                String id = videoIdOf(url);
                int side = variantShortSide(url);
                if (id != null && side > 0) {
                    byVideo.computeIfAbsent(id, k -> new HashMap<>()).put(side, url);
                }
            }
            if (!byVideo.isEmpty()) {
                StringBuffer sb = new StringBuffer();
                Matcher m = VIDEO_URL.matcher(out);
                while (m.find()) {
                    String raw = trimTail(m.group());
                    String tail = m.group().substring(raw.length());
                    String url = raw.replace("\\/", "/");
                    String replacement = raw;
                    String id = videoIdOf(url);
                    int side = variantShortSide(url);
                    if (id != null && side > 0) {
                        String chosen = chooseVariant(byVideo.get(id), cap, audioOnly);
                        int chosenSide = chosen == null ? 0 : variantShortSide(chosen);
                        // Only ever move DOWN in size.
                        if (chosen != null && chosenSide > 0 && chosenSide < side) {
                            replacement = raw.contains("\\/")
                                    ? chosen.replace("/", "\\/") : chosen;
                        }
                    }
                    m.appendReplacement(sb, Matcher.quoteReplacement(replacement + tail));
                }
                m.appendTail(sb);
                out = sb.toString();
            }
        }
        if (imageCapName != null && !imageCapName.isEmpty()) {
            StringBuffer sb = new StringBuffer();
            Matcher m = PBS_URL.matcher(out);
            while (m.find()) {
                String raw = trimTail(m.group());
                String tail = m.group().substring(raw.length());
                String url = raw.replace("\\/", "/");
                String downgraded = downgradeImageUrl(url, imageCapName);
                String replacement = raw.contains("\\/")
                        ? downgraded.replace("/", "\\/") : downgraded;
                m.appendReplacement(sb, Matcher.quoteReplacement(replacement + tail));
            }
            m.appendTail(sb);
            out = sb.toString();
        }
        return out;
    }

    private static String trimTail(String url) {
        int end = url.length();
        while (end > 0 && ")],.;".indexOf(url.charAt(end - 1)) >= 0) end--;
        return url.substring(0, end);
    }

    /**
     * Removes over-cap variants from an HLS master playlist so adaptive
     * playback cannot climb above the cap. Audio-only keeps only the
     * lowest-resolution entry. Playlists without RESOLUTION attributes, and
     * media (segment) playlists, pass through unchanged. If every variant
     * is over the cap the smallest one is kept.
     */
    static String filterHlsPlaylist(String text, int cap, boolean audioOnly) {
        if (text == null || !text.contains("#EXT-X-STREAM-INF")) return text;
        if (cap <= 0 && !audioOnly) return text;
        String[] lines = text.split("\n", -1);
        // Collect variant entries: [streamInfLineIndex, uriLineIndex, shortSide]
        List<int[]> entries = new ArrayList<>();
        Pattern resolution = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue;
            Matcher m = resolution.matcher(lines[i]);
            if (!m.find()) continue;
            int side = Math.min(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
            int uri = i + 1;
            while (uri < lines.length && lines[uri].startsWith("#")) uri++;
            if (uri < lines.length) entries.add(new int[]{i, uri, side});
        }
        if (entries.size() <= 1) return text;
        int smallest = Integer.MAX_VALUE;
        for (int[] e : entries) smallest = Math.min(smallest, e[2]);
        boolean[] drop = new boolean[lines.length];
        int kept = 0;
        for (int[] e : entries) {
            boolean keep = audioOnly ? e[2] == smallest : e[2] <= cap;
            if (keep) kept++;
        }
        if (kept == 0) { // all over cap: keep only the smallest
            for (int[] e : entries) {
                if (e[2] != smallest) { drop[e[0]] = true; drop[e[1]] = true; }
            }
        } else {
            boolean keptSmallest = false;
            for (int[] e : entries) {
                boolean keep = audioOnly
                        ? (e[2] == smallest && !keptSmallest)
                        : e[2] <= cap;
                if (keep) keptSmallest = true;
                else { drop[e[0]] = true; drop[e[1]] = true; }
            }
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (drop[i]) continue;
            sb.append(lines[i]);
            if (i < lines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ meter

    private static final Object METER_LOCK = new Object();
    private static final Map<String, Long> HOST_BYTES = new LinkedHashMap<>();
    private static long todayBytes;
    private static String meterDay = "";
    private static boolean meterLoaded;
    private static long lastPersistMs;
    private static long unpersistedBytes;

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** Caller must hold METER_LOCK. */
    private static void ensureMeterLoadedLocked() {
        String day = today();
        if (!meterLoaded) {
            meterLoaded = true;
            meterDay = day;
            SharedPreferences p = prefs();
            if (p != null) {
                if (day.equals(p.getString(KEY_DAY, ""))) {
                    todayBytes = p.getLong(KEY_TODAY_BYTES, 0);
                }
                String hosts = p.getString(KEY_HOST_BYTES, "");
                if (hosts != null) {
                    for (String pair : hosts.split(";")) {
                        int eq = pair.lastIndexOf('=');
                        if (eq > 0) {
                            try {
                                HOST_BYTES.put(pair.substring(0, eq),
                                        Long.parseLong(pair.substring(eq + 1)));
                            } catch (NumberFormatException ignored) { }
                        }
                    }
                }
            }
        } else if (!day.equals(meterDay)) {
            meterDay = day;
            todayBytes = 0; // daily budget resets; per-host totals keep running
        }
    }

    static void recordBytes(String host, long bytes) {
        if (bytes <= 0 || host == null || host.isEmpty()) return;
        synchronized (METER_LOCK) {
            ensureMeterLoadedLocked();
            HOST_BYTES.merge(host, bytes, Long::sum);
            todayBytes += bytes;
            unpersistedBytes += bytes;
            long now = System.currentTimeMillis();
            if (now - lastPersistMs > 5000 || unpersistedBytes > 256 * 1024) {
                persistMeterLocked(now);
            }
        }
    }

    /** Caller must hold METER_LOCK. */
    private static void persistMeterLocked(long now) {
        lastPersistMs = now;
        unpersistedBytes = 0;
        SharedPreferences p = prefs();
        if (p == null) return;
        StringBuilder hosts = new StringBuilder();
        for (Map.Entry<String, Long> e : HOST_BYTES.entrySet()) {
            if (hosts.length() > 0) hosts.append(';');
            hosts.append(e.getKey()).append('=').append(e.getValue());
        }
        p.edit()
                .putString(KEY_DAY, meterDay)
                .putLong(KEY_TODAY_BYTES, todayBytes)
                .putString(KEY_HOST_BYTES, hosts.toString())
                .apply();
    }

    public static long todayBytes() {
        synchronized (METER_LOCK) {
            ensureMeterLoadedLocked();
            return todayBytes;
        }
    }

    public static boolean budgetExceeded() {
        int budgetMb = dailyBudgetMb();
        return budgetMb > 0 && todayBytes() >= budgetMb * 1024L * 1024L;
    }

    public static String meterReport() {
        synchronized (METER_LOCK) {
            ensureMeterLoadedLocked();
            StringBuilder sb = new StringBuilder();
            sb.append("Hemat Kuota meter\n");
            sb.append("Today (").append(meterDay).append("): ")
                    .append(formatBytes(todayBytes));
            int budgetMb = dailyBudgetMb();
            if (budgetMb > 0) {
                sb.append(" of ").append(budgetMb).append(" MB budget");
                if (todayBytes >= budgetMb * 1024L * 1024L) {
                    sb.append(" — budget reached, text-only is ON");
                }
            }
            sb.append("\n\nPer host (since last reset):\n");
            if (HOST_BYTES.isEmpty()) {
                sb.append("(no traffic counted yet — enable the meter toggle)\n");
            } else {
                List<Map.Entry<String, Long>> sorted = new ArrayList<>(HOST_BYTES.entrySet());
                sorted.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
                long total = 0;
                for (Map.Entry<String, Long> e : sorted) {
                    total += e.getValue();
                    sb.append(e.getKey()).append(": ").append(formatBytes(e.getValue())).append('\n');
                }
                sb.append("Total: ").append(formatBytes(total)).append('\n');
            }
            sb.append("\nVideo cap: ").append(videoCap() == 0 ? "off" : videoCap() + "p")
                    .append(" · Audio-only: ").append(isAudioOnlyEnabled() ? "on" : "off")
                    .append(" · Image cap: ").append(imageCap().isEmpty() ? "off" : imageCap());
            return sb.toString();
        }
    }

    public static void resetMeter() {
        synchronized (METER_LOCK) {
            ensureMeterLoadedLocked();
            HOST_BYTES.clear();
            todayBytes = 0;
            persistMeterLocked(System.currentTimeMillis());
        }
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024));
    }

    // ------------------------------------------------------------- interceptor

    private static boolean hostMatches(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    static boolean isBlockedTelemetry(String host, String path) {
        for (String domain : BLOCKED_HOSTS) {
            if (hostMatches(host, domain)) return true;
        }
        // Client event logging ("jot") on X hosts: logging only, safe to 204.
        return (hostMatches(host, "x.com") || hostMatches(host, "twitter.com"))
                && path != null && path.contains("/jot/");
    }

    private static boolean isMediaHost(String host) {
        return host.equals("pbs.twimg.com") || host.equals("video.twimg.com")
                || host.equals("abs.twimg.com") || host.equals("ton.twimg.com")
                || host.equals("ton.x.com");
    }

    /** Relay target host for /__relay/&lt;host&gt;/... paths, else the host itself. */
    private static String effectiveHost(String host, String path) {
        if (RELAY_HOST.equals(host) && path != null) {
            int marker = path.indexOf("/__relay/");
            if (marker >= 0) {
                String rest = path.substring(marker + "/__relay/".length());
                int slash = rest.indexOf('/');
                String target = slash >= 0 ? rest.substring(0, slash) : rest;
                if (!target.isEmpty()) return target.toLowerCase(Locale.ROOT);
            }
        }
        return host;
    }

    private static Response synthetic204(Request request, String message) {
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(204)
                .message(message)
                .body(ResponseBody.create("", MediaType.get("text/plain")))
                .build();
    }

    public static final Interceptor INTERCEPTOR = chain -> {
        Request request = chain.request();
        boolean[] proceeded = {false};
        try {
            return intercept(chain, request, proceeded);
        } catch (IOException e) {
            throw e; // network failure: never retry by proceeding twice
        } catch (Throwable ignored) {
            // Fail open before the request left; after proceed() a failure
            // here means response handling already returned the response.
            if (proceeded[0]) throw new IOException("piko hemat kuota interceptor", ignored);
            return chain.proceed(request);
        }
    };

    private static Response intercept(Interceptor.Chain chain, Request request,
                                      boolean[] proceeded) throws IOException {
        int cap = videoCap();
        boolean audioOnly = isAudioOnlyEnabled();
        String imageCapName = imageCap();
        boolean textOnly = isTextOnlyEnabled() || budgetExceeded();
        boolean meter = isMeterEnabled() || dailyBudgetMb() > 0;
        boolean blockTelemetry = isBlockTelemetryEnabled();
        boolean noPrefetch = setting(SETTING_NO_AUTOPLAY_PREFETCH);
        if (cap <= 0 && !audioOnly && imageCapName.isEmpty() && !textOnly
                && !meter && !blockTelemetry && !noPrefetch) {
            proceeded[0] = true;
            return chain.proceed(request);
        }

        HttpUrl url = request.url();
        String host = url.host().toLowerCase(Locale.ROOT);
        String path = url.encodedPath() == null ? "" : url.encodedPath();
        String effective = effectiveHost(host, path);

        if (blockTelemetry && isBlockedTelemetry(effective, path)) {
            return synthetic204(request, "piko hemat kuota: telemetry blocked");
        }
        if (textOnly && isMediaHost(effective)) {
            return synthetic204(request, "piko hemat kuota: text-only media blocked");
        }
        if (noPrefetch) {
            String purpose = request.header("Purpose");
            if (purpose == null) purpose = request.header("Sec-Purpose");
            if (purpose != null && purpose.toLowerCase(Locale.ROOT).contains("prefetch")) {
                return synthetic204(request, "piko hemat kuota: prefetch blocked");
            }
        }

        // Direct media request rewrites (payload rewrite is the primary path;
        // this covers cached payloads and player-chosen variants).
        Request outgoing = request;
        if (effective.equals("pbs.twimg.com") && !imageCapName.isEmpty()
                && !RELAY_HOST.equals(host)) {
            String downgraded = downgradeImageUrl(url.toString(), imageCapName);
            if (!downgraded.equals(url.toString())) {
                HttpUrl parsed = HttpUrl.parse(downgraded);
                if (parsed != null) outgoing = request.newBuilder().url(parsed).build();
            }
        } else if (effective.equals("video.twimg.com") && (cap > 0 || audioOnly)
                && !RELAY_HOST.equals(host)) {
            String urlText = url.toString();
            learnVariant(urlText);
            int side = variantShortSide(urlText);
            String id = videoIdOf(urlText);
            if (side > 0 && id != null && (audioOnly || side > cap)) {
                String chosen = chooseVariant(LEARNED.get(id), cap, audioOnly);
                if (chosen != null && variantShortSide(chosen) < side) {
                    HttpUrl parsed = HttpUrl.parse(chosen);
                    if (parsed != null) outgoing = request.newBuilder().url(parsed).build();
                }
                // Unknown smaller variant: fail open (playback keeps working);
                // the payload rewrite normally prevents reaching this point.
            }
        }

        proceeded[0] = true;
        Response response = chain.proceed(outgoing);
        try {
            return handleResponse(response, effective, path, cap, audioOnly, imageCapName, meter);
        } catch (Throwable ignored) {
            return response;
        }
    }

    private static Response handleResponse(Response response, String effectiveHost,
                                           String path, int cap, boolean audioOnly,
                                           String imageCapName, boolean meter) {
        ResponseBody body = response.body();
        if (body == null) return response;

        // Meter first, on the original wire size when the server declared it.
        long declared = -1;
        String contentLength = response.header("Content-Length");
        if (contentLength != null) {
            try { declared = Long.parseLong(contentLength.trim()); }
            catch (NumberFormatException ignored) { }
        }
        boolean countedByHeader = false;
        if (meter && declared > 0) {
            recordBytes(effectiveHost, declared);
            countedByHeader = true;
        }

        MediaType type = body.contentType();
        String typeText = type == null ? "" : type.toString().toLowerCase(Locale.ROOT);
        boolean isHls = (cap > 0 || audioOnly)
                && (typeText.contains("mpegurl") || path.toLowerCase(Locale.ROOT).endsWith(".m3u8"));
        boolean isPayload = (cap > 0 || audioOnly || !imageCapName.isEmpty())
                && !isMediaHost(effectiveHost)
                && (typeText.contains("json") || typeText.contains("text"))
                && response.header("Content-Encoding") == null;

        if (isHls && declared >= 0 && declared <= MAX_REWRITE_BYTES) {
            try {
                String playlist = response.peekBody(MAX_REWRITE_BYTES).string();
                String filtered = filterHlsPlaylist(playlist, cap, audioOnly);
                if (!filtered.equals(playlist)) {
                    return rebuild(response, filtered, type);
                }
            } catch (IOException ignored) { }
        } else if (isPayload && (declared < 0 || declared <= MAX_REWRITE_BYTES)) {
            try {
                ResponseBody peeked = response.peekBody(MAX_REWRITE_BYTES);
                // A full peek buffer on a longer body means partial text:
                // rewriting it would truncate the payload, so skip.
                if (declared >= 0 || peeked.contentLength() < MAX_REWRITE_BYTES) {
                    String text = peeked.string();
                    String rewritten = rewritePayload(text, cap, audioOnly, imageCapName);
                    if (!rewritten.equals(text)) {
                        return rebuild(response, rewritten, type);
                    }
                }
            } catch (IOException ignored) { }
        }

        if (meter && !countedByHeader) {
            return response.newBuilder()
                    .body(new CountingBody(body, effectiveHost))
                    .build();
        }
        return response;
    }

    private static Response rebuild(Response response, String text, MediaType type) {
        return response.newBuilder()
                .removeHeader("Content-Length")
                .removeHeader("Content-Encoding")
                .body(ResponseBody.create(text,
                        type != null ? type : MediaType.get("application/json")))
                .build();
    }

    /** Counts bytes as the app actually reads them (chunked/gzip bodies). */
    private static final class CountingBody extends ResponseBody {
        private final ResponseBody delegate;
        private final String host;
        private BufferedSource source;

        CountingBody(ResponseBody delegate, String host) {
            this.delegate = delegate;
            this.host = host;
        }

        // Metering must never break the response the app is reading:
        // every delegate/metadata/counting failure degrades to
        // "unknown / uncounted", never to a crash in app code.
        @Override public MediaType contentType() {
            try {
                return delegate.contentType();
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Override public long contentLength() {
            try {
                return delegate.contentLength();
            } catch (Throwable ignored) {
                return -1;
            }
        }

        @Override
        public synchronized BufferedSource source() {
            if (source == null) {
                Source counting = new ForwardingSource(delegate.source()) {
                    @Override
                    public long read(Buffer sink, long byteCount) throws IOException {
                        long read = super.read(sink, byteCount);
                        if (read > 0) {
                            try {
                                recordBytes(host, read);
                            } catch (Throwable ignored) {
                                // Counting is best-effort; the bytes
                                // already read must reach the app.
                            }
                        }
                        return read;
                    }
                };
                source = Okio.buffer(counting);
            }
            return source;
        }

        @Override
        public void close() {
            // Close the delegate directly instead of the default
            // source().close(), which would create (and could fail
            // creating) the counting source for an unread body.
            try {
                delegate.close();
            } catch (Throwable ignored) { }
        }
    }

    // ---------------------------------------------------------------- actions

    private static void saveInt(Activity activity, String key, int value, String toast) {
        SharedPreferences p = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putInt(key, value).apply();
        Utils.showToastShort(toast);
    }

    /** Order 100: pick the video cap (off/240/360/480/720). */
    public static final class VideoCapAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            final int[] values = {0, 240, 360, 480, 720};
            final String[] labels = {"Off (no cap)", "240p", "360p", "480p", "720p"};
            int checked = 0;
            for (int i = 0; i < values.length; i++) {
                if (values[i] == videoCap()) checked = i;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Video quality cap")
                    .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                        saveInt(activity, KEY_VIDEO_CAP, values[which],
                                values[which] == 0 ? "Video cap off"
                                        : "Video capped at " + values[which] + "p");
                        dialog.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 120: pick the timeline image cap (off/small/medium/large). */
    public static final class ImageCapAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            final String[] values = {"", "small", "medium", "large"};
            final String[] labels = {
                    "Off (no cap)", "small (340px)", "medium (600px)", "large (1024px)"};
            int checked = 0;
            for (int i = 0; i < values.length; i++) {
                if (values[i].equals(imageCap())) checked = i;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Timeline image cap")
                    .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                .edit().putString(KEY_IMAGE_CAP, values[which]).apply();
                        Utils.showToastShort(values[which].isEmpty()
                                ? "Image cap off" : "Images capped at " + values[which]);
                        dialog.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 150: pick the daily budget; reaching it turns text-only on. */
    public static final class DailyBudgetAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            final int[] values = {0, 50, 100, 200, 500, 1000};
            final String[] labels = {
                    "Off", "50 MB/day", "100 MB/day", "200 MB/day",
                    "500 MB/day", "1000 MB/day"};
            int checked = 0;
            for (int i = 0; i < values.length; i++) {
                if (values[i] == dailyBudgetMb()) checked = i;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("Daily data budget")
                    .setMessage("When today's metered traffic reaches the budget, "
                            + "text-only mode turns on automatically until tomorrow. "
                            + "Today so far: " + formatBytes(todayBytes()) + ".")
                    .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                        saveInt(activity, KEY_BUDGET_MB, values[which],
                                values[which] == 0 ? "Daily budget off"
                                        : "Budget " + values[which] + " MB/day");
                        dialog.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 170: per-host meter report with reset. */
    public static final class MeterReportAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            TextView text = new TextView(activity);
            text.setText(meterReport());
            text.setTextIsSelectable(true);
            int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
            text.setPadding(pad, pad, pad, pad);
            ScrollView scroll = new ScrollView(activity);
            scroll.addView(text);
            new AlertDialog.Builder(activity)
                    .setTitle("Quota meter")
                    .setView(scroll)
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Reset meter", (dialog, which) -> {
                        resetMeter();
                        Utils.showToastShort("Quota meter reset");
                    })
                    .show();
        }
    }
}
