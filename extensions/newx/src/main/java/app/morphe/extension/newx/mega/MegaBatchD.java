/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.bookmarks.BookmarkFolderStore;
import app.morphe.extension.newx.timeline.NewXTimelineFilter;
import app.morphe.extension.shared.Utils;

/**
 * Batch D (orders 840-853): local timeline-post cache ("anti-delete"),
 * user-configured HTTPS webhook for newly seen posts, and auto-archive of
 * media from user-registered accounts, plus cache search / edit diff /
 * JSON-CSV-RSS export / extractive summary / snapshots (see
 * {@link MegaBatchDActions}).
 *
 * <p>Capture rides the proven timeline pass
 * ({@code NewXTimelineFilter.filterTimelineItems}) and its patch-time bridges
 * (post id / text / author screen name / author id / replied-post id). Media
 * URLs come only from {@code url=} labels in the post model's
 * {@code toString()}; post time is derived from the Snowflake id. No GraphQL
 * JSON is fabricated, no X cookies or auth headers are read or sent: the
 * webhook is a plain HTTPS POST of the cached post fields to a URL the user
 * typed in, and only for posts first seen after a baseline pass.
 *
 * <p>Honest limits: only posts that actually pass through a timeline on this
 * device are cached, so a post deleted before it was ever shown cannot be
 * recovered. Likes cannot be told apart from other timeline posts, so exports
 * label their source as {@code timeline-cache} or {@code bookmark-folder}
 * and never claim to be a likes export.
 */
public final class MegaBatchD {
    private static final String TAG = "piko-batchd";

    public static final String SETTING_ANTI_DELETE = "newx.advanced.mega_batchd_anti_delete"; // 840
    public static final String SETTING_WEBHOOK = "newx.advanced.mega_batchd_webhook"; // 841
    public static final String SETTING_AUTO_ARCHIVE = "newx.advanced.mega_batchd_auto_archive"; // 842

    static final String SOURCE_TIMELINE = "timeline-cache";
    static final String SOURCE_BOOKMARK = "bookmark-folder";

    private static final String STORE_FILE = "piko_batchd.json";
    private static final int MAX_POSTS = 2000;
    private static final int MAX_VERSIONS = 20;
    private static final int MAX_ITEMS_PER_PASS = 500;
    private static final int MAX_WEBHOOK_PER_PASS = 20;
    private static final long SNOWFLAKE_EPOCH_MS = 1288834974657L;
    private static final Pattern MEDIA_URL_PATTERN =
            Pattern.compile("url=(https://[^\\s,\\])}]+)");
    private static final Pattern WORD_PATTERN = Pattern.compile("[\\p{L}\\p{N}]{3,}");

    private static final Object LOCK = new Object();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "piko-batchd");
        thread.setDaemon(true);
        return thread;
    });

    // Guarded by LOCK.
    private static boolean loaded;
    private static final LinkedHashMap<String, PostRecord> POSTS = new LinkedHashMap<>();
    private static String webhookUrl = "";
    private static boolean webhookBaselineDone;
    private static final LinkedHashSet<String> archiveAccounts = new LinkedHashSet<>();
    private static final LinkedHashMap<String, Map<String, String>> snapshots = new LinkedHashMap<>();

    private MegaBatchD() {
    }

    /** One cached post. {@code versions} holds older texts, oldest first. */
    public static final class PostRecord {
        public String id;
        public String text = "";
        public String author = "";
        public String authorId = "";
        public String repliedPostId = "";
        public String source = SOURCE_TIMELINE;
        public long postedAtMillis;
        public long firstSeenMillis;
        public long lastSeenMillis;
        public final List<String> mediaUrls = new ArrayList<>();
        public final List<Version> versions = new ArrayList<>();

        public PostRecord(String id) {
            this.id = id;
        }
    }

    public static final class Version {
        public final String text;
        public final long seenAtMillis;

        public Version(String text, long seenAtMillis) {
            this.text = text == null ? "" : text;
            this.seenAtMillis = seenAtMillis;
        }
    }

    // ------------------------------------------------------------- settings

    private static boolean setting(String id) {
        try {
            if (!SettingsRegistry.isLoaded()) SettingsRegistry.load();
            return SettingsRegistry.getBooleanOrDefault(id, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isAntiDeleteEnabled() {
        return setting(SETTING_ANTI_DELETE);
    }

    public static boolean isWebhookEnabled() {
        return setting(SETTING_WEBHOOK);
    }

    public static boolean isAutoArchiveEnabled() {
        return setting(SETTING_AUTO_ARCHIVE);
    }

    // -------------------------------------------------------------- capture

    /**
     * Called from the timeline filter pass. Cheap no-op unless one of the
     * three Batch D toggles (840-842) is on. Never throws into the timeline.
     */
    public static void onTimelineItems(Object timelineItems) {
        try {
            boolean antiDelete = isAntiDeleteEnabled();
            boolean webhook = isWebhookEnabled();
            boolean archive = isAutoArchiveEnabled();
            if (!antiDelete && !webhook && !archive) return;
            if (!(timelineItems instanceof Iterable<?> iterable)) return;

            List<Object> posts = new ArrayList<>();
            collectPosts(iterable, posts, 0,
                    Collections.newSetFromMap(new IdentityHashMap<>()));
            if (posts.isEmpty()) return;

            long now = System.currentTimeMillis();
            List<PostRecord> newlySeen = new ArrayList<>();
            List<PostRecord> toArchive = new ArrayList<>();
            boolean changed = false;
            synchronized (LOCK) {
                ensureLoadedLocked();
                for (Object post : posts) {
                    String id = NewXTimelineFilter.batchDPostId(post);
                    if (id == null || id.isEmpty()) continue;
                    String text = nullToEmpty(NewXTimelineFilter.batchDPostText(post));
                    PostRecord record = POSTS.get(id);
                    if (record == null) {
                        record = new PostRecord(id);
                        record.text = text;
                        record.author = nullToEmpty(
                                NewXTimelineFilter.batchDAuthorScreenName(post));
                        record.authorId = nullToEmpty(
                                NewXTimelineFilter.batchDAuthorId(post));
                        record.repliedPostId = nullToEmpty(
                                NewXTimelineFilter.batchDRepliedPostId(post));
                        record.postedAtMillis = snowflakeMillis(id);
                        record.firstSeenMillis = now;
                        record.lastSeenMillis = now;
                        record.mediaUrls.addAll(extractMediaUrls(safeToString(post)));
                        POSTS.put(id, record);
                        newlySeen.add(record);
                        changed = true;
                    } else {
                        record.lastSeenMillis = now;
                        if (!record.text.equals(text)) {
                            // Edit history is retained only under the
                            // anti-delete toggle; the latest text always wins.
                            if (antiDelete && !record.text.isEmpty()) {
                                record.versions.add(new Version(record.text, now));
                                while (record.versions.size() > MAX_VERSIONS) {
                                    record.versions.remove(0);
                                }
                            }
                            record.text = text;
                            List<String> media = extractMediaUrls(safeToString(post));
                            if (!media.isEmpty()) {
                                record.mediaUrls.clear();
                                record.mediaUrls.addAll(media);
                            }
                            changed = true;
                        }
                    }
                    if (archive && !record.mediaUrls.isEmpty()
                            && archiveAccounts.contains(normalizeAccount(record.author))) {
                        toArchive.add(record);
                    }
                }
                pruneLocked();
                if (webhook && !webhookBaselineDone) {
                    // First pass after the webhook is configured only
                    // establishes the baseline, so enabling it does not
                    // flood the endpoint with the whole visible timeline.
                    webhookBaselineDone = true;
                    newlySeen.clear();
                    changed = true;
                }
            }
            if (changed) schedulePersist();
            if (webhook && !newlySeen.isEmpty()) {
                List<PostRecord> batch = newlySeen.size() > MAX_WEBHOOK_PER_PASS
                        ? new ArrayList<>(newlySeen.subList(0, MAX_WEBHOOK_PER_PASS))
                        : newlySeen;
                String url;
                synchronized (LOCK) {
                    url = webhookUrl;
                }
                if (isHttpsWebhookUrl(url)) {
                    EXECUTOR.execute(() -> sendWebhook(url, batch));
                }
            }
            if (!toArchive.isEmpty()) {
                EXECUTOR.execute(() -> archiveMedia(toArchive));
            }
        } catch (Throwable t) {
            Log.w(TAG, "timeline capture failed", t);
        }
    }

    private static void collectPosts(
            Iterable<?> items, List<Object> out, int depth, Set<Object> visited) {
        if (depth > 4 || out.size() >= MAX_ITEMS_PER_PASS) return;
        for (Object item : items) {
            if (item == null || out.size() >= MAX_ITEMS_PER_PASS) continue;
            try {
                if (NewXTimelineFilter.batchDIsModuleItem(item)) {
                    Object inner = NewXTimelineFilter.batchDModuleItem(item);
                    if (inner != null) collectOne(inner, out, depth, visited);
                } else {
                    collectOne(item, out, depth, visited);
                }
            } catch (Throwable ignored) {
                // A non-post timeline item must never break capture.
            }
        }
    }

    private static void collectOne(Object item, List<Object> out, int depth, Set<Object> visited) {
        if (!visited.add(item)) return;
        if (NewXTimelineFilter.batchDIsPost(item)) {
            out.add(item);
        } else if (NewXTimelineFilter.batchDIsModule(item)) {
            List<?> children = NewXTimelineFilter.batchDModuleChildren(item);
            if (children != null) collectPosts(children, out, depth + 1, visited);
        }
    }

    private static String safeToString(Object post) {
        try {
            String value = post.toString();
            return value == null ? "" : value;
        } catch (Throwable ignored) {
            return "";
        }
    }

    // ------------------------------------------------------- pure helpers

    /** Post time from a Snowflake id; 0 when the id is not numeric. */
    public static long snowflakeMillis(String postId) {
        try {
            long id = Long.parseLong(postId.trim());
            if (id <= 0) return 0L;
            return (id >> 22) + SNOWFLAKE_EPOCH_MS;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    /**
     * Media URLs from {@code url=} labels in a model {@code toString()} only,
     * restricted to twimg hosts so avatar/other URLs are not archived as post
     * media. Order-preserving, de-duplicated.
     */
    public static List<String> extractMediaUrls(String modelToString) {
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        if (modelToString == null || modelToString.isEmpty()) return new ArrayList<>(urls);
        Matcher matcher = MEDIA_URL_PATTERN.matcher(modelToString);
        while (matcher.find()) {
            String url = matcher.group(1);
            if (url == null) continue;
            // toString labels can glue trailing punctuation onto the URL.
            while (!url.isEmpty() && ".,;".indexOf(url.charAt(url.length() - 1)) >= 0) {
                url = url.substring(0, url.length() - 1);
            }
            String host = hostOf(url);
            if (host != null && (host.endsWith(".twimg.com") || host.equals("twimg.com"))) {
                urls.add(url);
            }
        }
        return new ArrayList<>(urls);
    }

    private static String hostOf(String url) {
        try {
            String host = new URL(url).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Webhook targets must be HTTPS URLs the user typed; nothing else. */
    public static boolean isHttpsWebhookUrl(String raw) {
        if (raw == null) return false;
        try {
            URL url = new URL(raw.trim());
            return "https".equalsIgnoreCase(url.getProtocol())
                    && url.getHost() != null && !url.getHost().isEmpty()
                    && url.getUserInfo() == null;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** "@Name " -> "name"; empty string for blank input. */
    public static String normalizeAccount(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        while (value.startsWith("@")) value = value.substring(1).trim();
        return value.toLowerCase(Locale.ROOT);
    }

    /** Case-insensitive substring search over text, author, id and media. */
    public static List<PostRecord> searchPosts(List<PostRecord> posts, String query) {
        List<PostRecord> result = new ArrayList<>();
        if (posts == null || query == null || query.trim().isEmpty()) return result;
        String needle = query.trim().toLowerCase(Locale.ROOT);
        for (PostRecord post : posts) {
            if (post.text.toLowerCase(Locale.ROOT).contains(needle)
                    || post.author.toLowerCase(Locale.ROOT).contains(needle)
                    || post.id.contains(needle)
                    || String.join(" ", post.mediaUrls).toLowerCase(Locale.ROOT).contains(needle)) {
                result.add(post);
            }
        }
        return result;
    }

    /**
     * Word-level diff between two texts: lines prefixed "- " (removed),
     * "+ " (added) and "  " (context, collapsed). LCS based, capped so a
     * huge post cannot blow up the dialog.
     */
    public static String wordDiff(String before, String after) {
        List<String> a = splitWords(before);
        List<String> b = splitWords(after);
        if (a.equals(b)) return "(no text change)";
        int cap = 400;
        if (a.size() > cap) a = a.subList(0, cap);
        if (b.size() > cap) b = b.subList(0, cap);
        int[][] lcs = new int[a.size() + 1][b.size() + 1];
        for (int i = a.size() - 1; i >= 0; i--) {
            for (int j = b.size() - 1; j >= 0; j--) {
                lcs[i][j] = a.get(i).equals(b.get(j))
                        ? lcs[i + 1][j + 1] + 1
                        : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
            }
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        int j = 0;
        int contextRun = 0;
        while (i < a.size() && j < b.size()) {
            if (a.get(i).equals(b.get(j))) {
                contextRun++;
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                appendContext(out, contextRun);
                contextRun = 0;
                out.append("- ").append(a.get(i)).append('\n');
                i++;
            } else {
                appendContext(out, contextRun);
                contextRun = 0;
                out.append("+ ").append(b.get(j)).append('\n');
                j++;
            }
        }
        while (i < a.size()) {
            appendContext(out, contextRun);
            contextRun = 0;
            out.append("- ").append(a.get(i++)).append('\n');
        }
        while (j < b.size()) {
            appendContext(out, contextRun);
            contextRun = 0;
            out.append("+ ").append(b.get(j++)).append('\n');
        }
        appendContext(out, contextRun);
        return out.toString().trim();
    }

    private static void appendContext(StringBuilder out, int words) {
        if (words > 0) out.append("  …").append(words).append(" unchanged word(s)\n");
    }

    private static List<String> splitWords(String text) {
        List<String> words = new ArrayList<>();
        if (text == null) return words;
        for (String word : text.trim().split("\\s+")) {
            if (!word.isEmpty()) words.add(word);
        }
        return words;
    }

    /**
     * Extractive summary: sentences from cached posts scored by in-corpus
     * term frequency, best first. Fully on-device, no model involved.
     */
    public static List<String> extractiveSummary(List<PostRecord> posts, int maxSentences) {
        List<String> result = new ArrayList<>();
        if (posts == null || posts.isEmpty() || maxSentences <= 0) return result;
        Map<String, Integer> frequency = new HashMap<>();
        List<String[]> sentences = new ArrayList<>(); // [sentence, author, id]
        for (PostRecord post : posts) {
            for (String sentence : post.text.split("(?<=[.!?])\\s+|\\n+")) {
                String trimmed = sentence.trim();
                if (trimmed.length() < 20) continue;
                sentences.add(new String[]{trimmed, post.author, post.id});
                Matcher matcher = WORD_PATTERN.matcher(trimmed.toLowerCase(Locale.ROOT));
                Set<String> seen = new HashSet<>();
                while (matcher.find()) {
                    if (seen.add(matcher.group())) {
                        frequency.merge(matcher.group(), 1, Integer::sum);
                    }
                }
            }
        }
        sentences.sort((x, y) -> Double.compare(
                sentenceScore(y[0], frequency), sentenceScore(x[0], frequency)));
        Set<String> used = new HashSet<>();
        for (String[] sentence : sentences) {
            if (result.size() >= maxSentences) break;
            if (!used.add(sentence[0].toLowerCase(Locale.ROOT))) continue;
            result.add(sentence[0] + "  (@" + sentence[1] + ", " + sentence[2] + ")");
        }
        return result;
    }

    private static double sentenceScore(String sentence, Map<String, Integer> frequency) {
        Matcher matcher = WORD_PATTERN.matcher(sentence.toLowerCase(Locale.ROOT));
        int total = 0;
        int words = 0;
        while (matcher.find()) {
            total += frequency.getOrDefault(matcher.group(), 0);
            words++;
        }
        return words == 0 ? 0 : (double) total / Math.sqrt(words);
    }

    /** Snapshot comparison: ids added / removed / text-changed. */
    public static String snapshotDiff(Map<String, String> before, Map<String, String> after) {
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, String> entry : after.entrySet()) {
            String old = before.get(entry.getKey());
            if (old == null) added.add(entry.getKey());
            else if (!old.equals(entry.getValue())) changed.add(entry.getKey());
        }
        for (String id : before.keySet()) {
            if (!after.containsKey(id)) removed.add(id);
        }
        StringBuilder out = new StringBuilder();
        out.append("Added: ").append(added.size())
                .append("\nRemoved: ").append(removed.size())
                .append("\nText changed: ").append(changed.size());
        appendIds(out, "Added ids", added);
        appendIds(out, "Removed ids", removed);
        appendIds(out, "Changed ids", changed);
        return out.toString();
    }

    private static void appendIds(StringBuilder out, String label, List<String> ids) {
        if (ids.isEmpty()) return;
        out.append('\n').append(label).append(": ");
        int shown = Math.min(ids.size(), 30);
        out.append(String.join(", ", ids.subList(0, shown)));
        if (ids.size() > shown) out.append(", …");
    }

    // ------------------------------------------------------------- exports

    public static String toCsv(List<PostRecord> posts) {
        StringBuilder out = new StringBuilder(
                "id,source,author,author_id,replied_post_id,posted_at_millis,"
                        + "first_seen_millis,last_seen_millis,text,media_urls\n");
        for (PostRecord post : posts) {
            out.append(csv(post.id)).append(',')
                    .append(csv(post.source)).append(',')
                    .append(csv(post.author)).append(',')
                    .append(csv(post.authorId)).append(',')
                    .append(csv(post.repliedPostId)).append(',')
                    .append(post.postedAtMillis).append(',')
                    .append(post.firstSeenMillis).append(',')
                    .append(post.lastSeenMillis).append(',')
                    .append(csv(post.text)).append(',')
                    .append(csv(String.join(" ", post.mediaUrls)))
                    .append('\n');
        }
        return out.toString();
    }

    private static String csv(String value) {
        String safe = value == null ? "" : value;
        return '"' + safe.replace("\"", "\"\"") + '"';
    }

    public static String toRss(List<PostRecord> posts, String title) {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        StringBuilder out = new StringBuilder();
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<rss version=\"2.0\"><channel>\n");
        out.append("<title>").append(xml(title)).append("</title>\n");
        out.append("<description>Local piko Batch D cache export. Source is labelled per item; "
                + "likes cannot be distinguished from other timeline posts.</description>\n");
        for (PostRecord post : posts) {
            out.append("<item>\n<title>").append(xml("@" + post.author + ": "
                    + firstLine(post.text))).append("</title>\n");
            out.append("<link>https://x.com/").append(xml(post.author))
                    .append("/status/").append(xml(post.id)).append("</link>\n");
            out.append("<guid isPermaLink=\"false\">").append(xml(post.source + ":" + post.id))
                    .append("</guid>\n");
            if (post.postedAtMillis > 0) {
                out.append("<pubDate>").append(format.format(new Date(post.postedAtMillis)))
                        .append("</pubDate>\n");
            }
            out.append("<description>").append(xml(post.text)).append("</description>\n");
            for (String media : post.mediaUrls) {
                out.append("<enclosure url=\"").append(xml(media)).append("\" />\n");
            }
            out.append("</item>\n");
        }
        out.append("</channel></rss>\n");
        return out.toString();
    }

    private static String firstLine(String text) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return line.length() > 80 ? line.substring(0, 80) + "…" : line;
    }

    private static String xml(String value) {
        return (value == null ? "" : value)
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    public static JSONObject postToJson(PostRecord post) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("id", post.id);
        obj.put("source", post.source);
        obj.put("author", post.author);
        obj.put("authorId", post.authorId);
        obj.put("repliedPostId", post.repliedPostId);
        obj.put("postedAtMillis", post.postedAtMillis);
        obj.put("firstSeenMillis", post.firstSeenMillis);
        obj.put("lastSeenMillis", post.lastSeenMillis);
        obj.put("text", post.text);
        obj.put("mediaUrls", new JSONArray(post.mediaUrls));
        JSONArray versions = new JSONArray();
        for (Version version : post.versions) {
            JSONObject entry = new JSONObject();
            entry.put("text", version.text);
            entry.put("seenAtMillis", version.seenAtMillis);
            versions.put(entry);
        }
        obj.put("versions", versions);
        return obj;
    }

    // ------------------------------------------------------------ accessors

    /** Cached timeline posts, newest first-seen first. */
    public static List<PostRecord> cachedPosts() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            List<PostRecord> posts = new ArrayList<>(POSTS.values());
            posts.sort(Comparator.comparingLong((PostRecord p) -> p.firstSeenMillis).reversed());
            return posts;
        }
    }

    /**
     * Cache plus bookmark-folder snapshots for export, each labelled with its
     * real source. Likes are not distinguishable and are never claimed.
     */
    public static List<PostRecord> exportPosts(Context context) {
        List<PostRecord> posts = cachedPosts();
        Set<String> seen = new HashSet<>();
        for (PostRecord post : posts) seen.add(post.id);
        try {
            Context appContext = context != null ? context.getApplicationContext() : Utils.getContext();
            for (BookmarkFolderStore.SavedPost saved
                    : BookmarkFolderStore.shared().allSavedPosts(appContext)) {
                if (saved.getId() == null || !seen.add(saved.getId())) continue;
                PostRecord record = new PostRecord(saved.getId());
                record.source = SOURCE_BOOKMARK;
                record.text = nullToEmpty(saved.getText());
                record.author = nullToEmpty(saved.getAuthorUsername());
                record.postedAtMillis = saved.getPostedAtMillis() != null
                        ? saved.getPostedAtMillis() : snowflakeMillis(saved.getId());
                record.firstSeenMillis = saved.getSavedAtMillis();
                record.lastSeenMillis = saved.getSavedAtMillis();
                for (BookmarkFolderStore.MediaItem media : saved.getMedia()) {
                    if (media.getUrl() != null) record.mediaUrls.add(media.getUrl());
                }
                posts.add(record);
            }
        } catch (Throwable t) {
            Log.w(TAG, "bookmark export merge failed", t);
        }
        return posts;
    }

    public static String getWebhookUrl() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            return webhookUrl;
        }
    }

    /** Saves (or clears, when blank) the webhook URL and resets the baseline. */
    public static boolean setWebhookUrl(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!value.isEmpty() && !isHttpsWebhookUrl(value)) return false;
        synchronized (LOCK) {
            ensureLoadedLocked();
            webhookUrl = value;
            webhookBaselineDone = false;
        }
        schedulePersist();
        return true;
    }

    public static List<String> getArchiveAccounts() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            return new ArrayList<>(archiveAccounts);
        }
    }

    public static void setArchiveAccounts(List<String> accounts) {
        synchronized (LOCK) {
            ensureLoadedLocked();
            archiveAccounts.clear();
            if (accounts != null) {
                for (String account : accounts) {
                    String normalized = normalizeAccount(account);
                    if (!normalized.isEmpty()) archiveAccounts.add(normalized);
                }
            }
        }
        schedulePersist();
    }

    /** Downloads cached media for registered accounts; returns queued count. */
    public static int runAutoArchiveNow() {
        List<PostRecord> targets = new ArrayList<>();
        synchronized (LOCK) {
            ensureLoadedLocked();
            for (PostRecord post : POSTS.values()) {
                if (!post.mediaUrls.isEmpty()
                        && archiveAccounts.contains(normalizeAccount(post.author))) {
                    targets.add(post);
                }
            }
        }
        if (!targets.isEmpty()) EXECUTOR.execute(() -> archiveMedia(targets));
        return targets.size();
    }

    public static String saveSnapshot(String name) {
        String key = name == null || name.trim().isEmpty()
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date())
                : name.trim();
        synchronized (LOCK) {
            ensureLoadedLocked();
            Map<String, String> snapshot = new LinkedHashMap<>();
            for (PostRecord post : POSTS.values()) snapshot.put(post.id, post.text);
            snapshots.put(key, snapshot);
            while (snapshots.size() > 10) {
                snapshots.remove(snapshots.keySet().iterator().next());
            }
        }
        schedulePersist();
        return key;
    }

    /** Compares the newest snapshot with the current cache; null if none. */
    public static String compareLatestSnapshot() {
        synchronized (LOCK) {
            ensureLoadedLocked();
            if (snapshots.isEmpty()) return null;
            String name = null;
            Map<String, String> snapshot = null;
            for (Map.Entry<String, Map<String, String>> entry : snapshots.entrySet()) {
                name = entry.getKey();
                snapshot = entry.getValue();
            }
            Map<String, String> current = new LinkedHashMap<>();
            for (PostRecord post : POSTS.values()) current.put(post.id, post.text);
            return "Snapshot \"" + name + "\" (" + snapshot.size() + " posts) vs cache ("
                    + current.size() + " posts)\n" + snapshotDiff(snapshot, current);
        }
    }

    public static int clearCache() {
        int removed;
        synchronized (LOCK) {
            ensureLoadedLocked();
            removed = POSTS.size();
            POSTS.clear();
            snapshots.clear();
            webhookBaselineDone = false;
        }
        schedulePersist();
        return removed;
    }

    /** Writes an export file into Downloads/piko-batchd; null on failure. */
    public static File writeExport(Context context, String fileName, String content) {
        try {
            Context appContext = context != null ? context.getApplicationContext() : Utils.getContext();
            File folder = exportFolder(appContext);
            if (folder == null) return null;
            File out = new File(folder, fileName);
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "export write failed", t);
            return null;
        }
    }

    private static File exportFolder(Context context) {
        File downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        File folder = downloads != null ? new File(downloads, "piko-batchd") : null;
        if (folder != null && (folder.isDirectory() || folder.mkdirs())) return folder;
        if (context != null) {
            File fallback = new File(
                    context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "piko-batchd");
            if (fallback.isDirectory() || fallback.mkdirs()) return fallback;
        }
        return null;
    }

    // --------------------------------------------------- webhook / archive

    /**
     * Plain HTTPS POST of newly seen posts to the user's own URL. No auth
     * header, no cookies, one attempt per batch, capped per pass.
     */
    private static void sendWebhook(String url, List<PostRecord> batch) {
        HttpURLConnection connection = null;
        try {
            JSONArray posts = new JSONArray();
            for (PostRecord post : batch) posts.put(postToJson(post));
            JSONObject payload = new JSONObject();
            payload.put("source", "piko-batchd");
            payload.put("posts", posts);
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            int code = connection.getResponseCode();
            Log.i(TAG, "webhook sent " + batch.size() + " post(s), HTTP " + code);
        } catch (Throwable t) {
            Log.w(TAG, "webhook send failed", t);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void archiveMedia(List<PostRecord> posts) {
        Context context = Utils.getContext();
        File base = exportFolder(context);
        if (base == null) return;
        File root = new File(base, "archive");
        for (PostRecord post : posts) {
            File folder = new File(root, normalizeAccount(post.author).isEmpty()
                    ? "unknown" : normalizeAccount(post.author));
            if (!folder.isDirectory() && !folder.mkdirs()) continue;
            for (String url : post.mediaUrls) {
                File target = new File(folder, post.id + "-" + mediaFileName(url));
                if (target.isFile() && target.length() > 0) continue;
                downloadOne(url, target);
            }
        }
    }

    private static String mediaFileName(String url) {
        String path = url;
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        String name = path.substring(path.lastIndexOf('/') + 1)
                .replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "media";
        return name + "-" + shortHash(url);
    }

    private static String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
            return hex.toString();
        } catch (Exception ignored) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static void downloadOne(String url, File target) {
        File part = new File(target.getParentFile(), target.getName() + ".part");
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(60000);
            connection.setInstanceFollowRedirects(true);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) return;
            try (InputStream in = connection.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            }
            if (part.length() == 0 || !part.renameTo(target)) part.delete();
        } catch (Throwable t) {
            Log.w(TAG, "archive download failed", t);
            part.delete();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    // ---------------------------------------------------------- persistence

    private static void pruneLocked() {
        while (POSTS.size() > MAX_POSTS) {
            String oldestId = null;
            long oldest = Long.MAX_VALUE;
            for (PostRecord post : POSTS.values()) {
                if (post.lastSeenMillis < oldest) {
                    oldest = post.lastSeenMillis;
                    oldestId = post.id;
                }
            }
            if (oldestId == null) break;
            POSTS.remove(oldestId);
        }
    }

    private static File storeFile() {
        Context context = Utils.getContext();
        return context == null ? null : new File(context.getFilesDir(), STORE_FILE);
    }

    private static void ensureLoadedLocked() {
        if (loaded) return;
        loaded = true;
        try {
            File file = storeFile();
            if (file == null || !file.isFile()) return;
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            try (FileInputStream in = new FileInputStream(file)) {
                byte[] chunk = new byte[64 * 1024];
                int read;
                while ((read = in.read(chunk)) != -1) buffer.write(chunk, 0, read);
            }
            byte[] bytes = buffer.toByteArray();
            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            webhookUrl = root.optString("webhookUrl", "");
            webhookBaselineDone = root.optBoolean("webhookBaselineDone", false);
            JSONArray accounts = root.optJSONArray("archiveAccounts");
            if (accounts != null) {
                for (int i = 0; i < accounts.length(); i++) {
                    String account = normalizeAccount(accounts.optString(i, ""));
                    if (!account.isEmpty()) archiveAccounts.add(account);
                }
            }
            JSONArray posts = root.optJSONArray("posts");
            if (posts != null) {
                for (int i = 0; i < posts.length(); i++) {
                    JSONObject obj = posts.optJSONObject(i);
                    if (obj == null) continue;
                    PostRecord record = postFromJson(obj);
                    if (record != null) POSTS.put(record.id, record);
                }
            }
            JSONObject snaps = root.optJSONObject("snapshots");
            if (snaps != null) {
                JSONArray names = snaps.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String name = names.optString(i);
                        JSONObject entries = snaps.optJSONObject(name);
                        if (entries == null) continue;
                        Map<String, String> snapshot = new LinkedHashMap<>();
                        JSONArray ids = entries.names();
                        if (ids != null) {
                            for (int j = 0; j < ids.length(); j++) {
                                String id = ids.optString(j);
                                snapshot.put(id, entries.optString(id, ""));
                            }
                        }
                        snapshots.put(name, snapshot);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "cache load failed", t);
        }
    }

    private static PostRecord postFromJson(JSONObject obj) {
        String id = obj.optString("id", "");
        if (id.isEmpty()) return null;
        PostRecord record = new PostRecord(id);
        record.source = obj.optString("source", SOURCE_TIMELINE);
        record.author = obj.optString("author", "");
        record.authorId = obj.optString("authorId", "");
        record.repliedPostId = obj.optString("repliedPostId", "");
        record.postedAtMillis = obj.optLong("postedAtMillis", snowflakeMillis(id));
        record.firstSeenMillis = obj.optLong("firstSeenMillis", 0L);
        record.lastSeenMillis = obj.optLong("lastSeenMillis", 0L);
        record.text = obj.optString("text", "");
        JSONArray media = obj.optJSONArray("mediaUrls");
        if (media != null) {
            for (int i = 0; i < media.length(); i++) {
                String url = media.optString(i, "");
                if (!url.isEmpty()) record.mediaUrls.add(url);
            }
        }
        JSONArray versions = obj.optJSONArray("versions");
        if (versions != null) {
            for (int i = 0; i < versions.length(); i++) {
                JSONObject entry = versions.optJSONObject(i);
                if (entry != null) {
                    record.versions.add(new Version(
                            entry.optString("text", ""), entry.optLong("seenAtMillis", 0L)));
                }
            }
        }
        return record;
    }

    private static void schedulePersist() {
        EXECUTOR.execute(() -> {
            try {
                String json;
                synchronized (LOCK) {
                    JSONObject root = new JSONObject();
                    root.put("webhookUrl", webhookUrl);
                    root.put("webhookBaselineDone", webhookBaselineDone);
                    root.put("archiveAccounts", new JSONArray(archiveAccounts));
                    JSONArray posts = new JSONArray();
                    for (PostRecord post : POSTS.values()) posts.put(postToJson(post));
                    root.put("posts", posts);
                    JSONObject snaps = new JSONObject();
                    for (Map.Entry<String, Map<String, String>> entry : snapshots.entrySet()) {
                        snaps.put(entry.getKey(), new JSONObject(entry.getValue()));
                    }
                    root.put("snapshots", snaps);
                    json = root.toString();
                }
                File file = storeFile();
                if (file == null) return;
                File part = new File(file.getParentFile(), STORE_FILE + ".part");
                try (FileOutputStream out = new FileOutputStream(part)) {
                    out.write(json.getBytes(StandardCharsets.UTF_8));
                }
                if (!part.renameTo(file)) part.delete();
            } catch (Throwable t) {
                Log.w(TAG, "cache persist failed", t);
            }
        });
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
