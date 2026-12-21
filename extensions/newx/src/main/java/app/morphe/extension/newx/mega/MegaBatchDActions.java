/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * Settings entry points for Batch D (orders 843-853 in Settings &gt; Advanced):
 * view / search the local post cache, edit diffs, JSON/CSV/RSS export to
 * Downloads, extractive summary, snapshots, auto-archive accounts, webhook
 * setup and cache clearing. All data stays on device except the webhook the
 * user configured themselves (order 841/852).
 */
public final class MegaBatchDActions {
    private MegaBatchDActions() {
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

    private static String describe(MegaBatchD.PostRecord post) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        String when = post.postedAtMillis > 0
                ? format.format(new Date(post.postedAtMillis)) : "?";
        StringBuilder line = new StringBuilder();
        line.append('@').append(post.author.isEmpty() ? "?" : post.author)
                .append(" · ").append(when)
                .append(" · ").append(post.id)
                .append(" · ").append(post.source);
        if (!post.versions.isEmpty()) {
            line.append(" · edited x").append(post.versions.size());
        }
        if (!post.mediaUrls.isEmpty()) {
            line.append(" · media x").append(post.mediaUrls.size());
        }
        line.append('\n').append(post.text);
        return line.toString();
    }

    private static String describeAll(List<MegaBatchD.PostRecord> posts, int limit) {
        StringBuilder out = new StringBuilder();
        int shown = Math.min(posts.size(), limit);
        for (int i = 0; i < shown; i++) {
            if (i > 0) out.append("\n\n");
            out.append(describe(posts.get(i)));
        }
        if (posts.size() > shown) {
            out.append("\n\n… ").append(posts.size() - shown).append(" more (export to see all)");
        }
        return out.toString();
    }

    private static void runExport(Activity activity, String kind) {
        Thread thread = new Thread(() -> {
            try {
                List<MegaBatchD.PostRecord> posts = MegaBatchD.exportPosts(activity);
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new Date());
                String content;
                String fileName;
                switch (kind) {
                    case "csv" -> {
                        content = MegaBatchD.toCsv(posts);
                        fileName = "piko-batchd-" + stamp + ".csv";
                    }
                    case "rss" -> {
                        content = MegaBatchD.toRss(posts, "piko Batch D cache");
                        fileName = "piko-batchd-" + stamp + ".xml";
                    }
                    default -> {
                        JSONArray array = new JSONArray();
                        for (MegaBatchD.PostRecord post : posts) {
                            array.put(MegaBatchD.postToJson(post));
                        }
                        JSONObject root = new JSONObject();
                        root.put("source", "piko-batchd");
                        root.put("note", "Per-item source is timeline-cache or "
                                + "bookmark-folder. Likes cannot be distinguished "
                                + "from other timeline posts, so this is not a likes export.");
                        root.put("posts", array);
                        content = root.toString(2);
                        fileName = "piko-batchd-" + stamp + ".json";
                    }
                }
                File out = MegaBatchD.writeExport(activity, fileName, content);
                activity.runOnUiThread(() -> Utils.showToastShort(out != null
                        ? "Exported " + posts.size() + " posts: " + out.getAbsolutePath()
                        : "Export failed: no writable Downloads folder"));
            } catch (Throwable err) {
                activity.runOnUiThread(() ->
                        Utils.showToastShort("Export failed: " + err.getMessage()));
            }
        }, "piko-batchd-export");
        thread.setDaemon(true);
        thread.start();
    }

    /** Order 843: View the local anti-delete cache. */
    public static final class ViewCacheAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            List<MegaBatchD.PostRecord> posts = MegaBatchD.cachedPosts();
            if (posts.isEmpty()) {
                showScrollDialog(activity, "Batch D cache",
                        "Cache is empty. Turn on anti-delete (840), webhook (841) or "
                                + "auto-archive (842), then browse a timeline. Only posts "
                                + "shown on this device can be cached.");
                return;
            }
            showScrollDialog(activity, "Batch D cache (" + posts.size() + ")",
                    describeAll(posts, 50));
        }
    }

    /** Order 844: Full-text search over the cache. */
    public static final class SearchCacheAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            EditText input = new EditText(activity);
            input.setHint("Search text, @author, post id or media URL");
            new AlertDialog.Builder(activity)
                    .setTitle("Search Batch D cache")
                    .setView(input)
                    .setPositiveButton("Search", (d, w) -> {
                        String query = input.getText() == null
                                ? "" : input.getText().toString().trim();
                        if (query.isEmpty()) {
                            Utils.showToastShort("Query is empty");
                            return;
                        }
                        List<MegaBatchD.PostRecord> hits =
                                MegaBatchD.searchPosts(MegaBatchD.cachedPosts(), query);
                        showScrollDialog(activity,
                                "Results for \"" + query + "\" (" + hits.size() + ")",
                                hits.isEmpty() ? "No cached post matches."
                                        : describeAll(hits, 50));
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 845: Edit diffs from locally cached versions. */
    public static final class EditDiffAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            StringBuilder out = new StringBuilder();
            int edited = 0;
            for (MegaBatchD.PostRecord post : MegaBatchD.cachedPosts()) {
                if (post.versions.isEmpty()) continue;
                edited++;
                if (edited > 20) continue;
                if (out.length() > 0) out.append("\n\n");
                out.append('@').append(post.author).append(" · ").append(post.id)
                        .append(" (").append(post.versions.size()).append(" older version(s))\n");
                MegaBatchD.Version oldest = post.versions.get(0);
                out.append(MegaBatchD.wordDiff(oldest.text, post.text));
            }
            showScrollDialog(activity, "Edit diffs (" + edited + ")",
                    edited == 0
                            ? "No edited post in cache yet. Diffs compare the first cached "
                            + "text with the latest; X's own edit history is not fetched."
                            : out.toString());
        }
    }

    /** Order 846: Export cache + bookmark folders as JSON to Downloads. */
    public static final class ExportJsonAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity != null) runExport(activity, "json");
        }
    }

    /** Order 847: Export cache + bookmark folders as CSV to Downloads. */
    public static final class ExportCsvAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity != null) runExport(activity, "csv");
        }
    }

    /** Order 848: Export cache + bookmark folders as RSS to Downloads. */
    public static final class ExportRssAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity != null) runExport(activity, "rss");
        }
    }

    /** Order 849: On-device extractive summary of cached posts. */
    public static final class SummaryAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            EditText input = new EditText(activity);
            input.setHint("Optional @author filter (blank = all cached)");
            new AlertDialog.Builder(activity)
                    .setTitle("Extractive summary")
                    .setMessage("Picks the most representative sentences from the cache, "
                            + "on-device. No AI model, nothing uploaded.")
                    .setView(input)
                    .setPositiveButton("Summarize", (d, w) -> {
                        String author = MegaBatchD.normalizeAccount(
                                input.getText() == null ? "" : input.getText().toString());
                        List<MegaBatchD.PostRecord> posts = new ArrayList<>();
                        for (MegaBatchD.PostRecord post : MegaBatchD.cachedPosts()) {
                            if (author.isEmpty()
                                    || author.equals(MegaBatchD.normalizeAccount(post.author))) {
                                posts.add(post);
                            }
                        }
                        List<String> summary = MegaBatchD.extractiveSummary(posts, 10);
                        showScrollDialog(activity,
                                "Summary (" + posts.size() + " posts)",
                                summary.isEmpty()
                                        ? "Not enough cached text to summarize."
                                        : "• " + String.join("\n\n• ", summary));
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 850: Save a cache snapshot / compare the newest with now. */
    public static final class SnapshotAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            EditText input = new EditText(activity);
            input.setHint("Snapshot name (blank = timestamp)");
            new AlertDialog.Builder(activity)
                    .setTitle("Cache snapshot")
                    .setMessage("A snapshot stores post id + text. Compare shows added, "
                            + "removed and text-changed posts since the newest snapshot.")
                    .setView(input)
                    .setPositiveButton("Save snapshot", (d, w) -> {
                        String name = MegaBatchD.saveSnapshot(
                                input.getText() == null ? "" : input.getText().toString());
                        Utils.showToastShort("Snapshot saved: " + name);
                    })
                    .setNeutralButton("Compare", (d, w) -> {
                        String diff = MegaBatchD.compareLatestSnapshot();
                        showScrollDialog(activity, "Snapshot compare",
                                diff == null ? "No snapshot saved yet." : diff);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 851: Registered auto-archive accounts + run archive now. */
    public static final class ArchiveAccountsAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            EditText input = new EditText(activity);
            input.setHint("One @account per line");
            input.setMinLines(4);
            input.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            input.setText(String.join("\n", MegaBatchD.getArchiveAccounts()));
            new AlertDialog.Builder(activity)
                    .setTitle("Auto-archive accounts")
                    .setMessage("Media from these accounts is downloaded to "
                            + "Downloads/piko-batchd/archive/<account> when their posts "
                            + "pass through a timeline (toggle 842 on), or now from cache.")
                    .setView(input)
                    .setPositiveButton("Save", (d, w) -> {
                        saveAccounts(input);
                        Utils.showToastShort("Auto-archive accounts saved: "
                                + MegaBatchD.getArchiveAccounts().size());
                    })
                    .setNeutralButton("Save + run now", (d, w) -> {
                        saveAccounts(input);
                        int queued = MegaBatchD.runAutoArchiveNow();
                        Utils.showToastShort(queued > 0
                                ? "Archiving media from " + queued + " cached post(s)…"
                                : "No cached media for registered accounts");
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }

        private static void saveAccounts(EditText input) {
            String raw = input.getText() == null ? "" : input.getText().toString();
            List<String> accounts = new ArrayList<>();
            for (String line : raw.split("[\\n,]")) {
                String account = MegaBatchD.normalizeAccount(line);
                if (!account.isEmpty()) accounts.add(account);
            }
            MegaBatchD.setArchiveAccounts(accounts);
        }
    }

    /** Order 852: Configure the user webhook URL (HTTPS only, no auth). */
    public static final class WebhookSetupAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            EditText input = new EditText(activity);
            input.setHint("https://your-server.example/hook");
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            input.setText(MegaBatchD.getWebhookUrl());
            new AlertDialog.Builder(activity)
                    .setTitle("Batch D webhook")
                    .setMessage("Newly seen timeline posts are POSTed as JSON to this URL "
                            + "when toggle 841 is on. HTTPS only, no cookies or auth headers "
                            + "are sent. The first timeline pass after saving only sets the "
                            + "baseline, so the visible timeline is not flooded. "
                            + "Clear the field to remove the URL.")
                    .setView(input)
                    .setPositiveButton("Save", (d, w) -> {
                        String raw = input.getText() == null
                                ? "" : input.getText().toString().trim();
                        if (MegaBatchD.setWebhookUrl(raw)) {
                            Utils.showToastShort(raw.isEmpty()
                                    ? "Webhook URL removed" : "Webhook URL saved");
                        } else {
                            Utils.showToastShort("Invalid URL: HTTPS without userinfo required");
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** Order 853: Clear the Batch D cache and snapshots. */
    public static final class ClearCacheAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            new AlertDialog.Builder(activity)
                    .setTitle("Clear Batch D cache?")
                    .setMessage("Deletes cached posts, edit versions and snapshots on this "
                            + "device. Webhook URL and auto-archive accounts are kept. "
                            + "Exported files in Downloads are not touched.")
                    .setPositiveButton("Clear", (d, w) -> {
                        int removed = MegaBatchD.clearCache();
                        Utils.showToastShort("Cache cleared (" + removed + " posts)");
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }
}
