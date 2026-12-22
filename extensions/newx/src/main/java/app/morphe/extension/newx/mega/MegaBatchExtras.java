/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.hardware.biometrics.BiometricPrompt;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.InputType;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.newx.featureswitches.FeatureSwitchStore;
import app.morphe.extension.shared.Utils;

/**
 * Batch C extras (Advanced orders 823-828). Bucket viewer, storage
 * inventory, soundboard and playground are gated by the batch toggle
 * (order 820, default OFF); the biometric app-lock has its own toggle
 * (order 827, default OFF) plus a lock-now/test action (order 828).
 *
 * <p>Everything here is local and read-only except the app-lock gate
 * itself: the bucket viewer only reads {@link FeatureSwitchStore}
 * snapshots (it never writes an override and never triggers an
 * impression), storage inventory only measures, the soundboard only
 * plays sounds already inside the installed X build, and the
 * playground renders pasted text in a network-blocked WebView with no
 * JavaScript bridge.
 */
public final class MegaBatchExtras {
    private MegaBatchExtras() {
    }

    static final String APP_LOCK_SETTING_ID = "newx.advanced.mega_batch_ml_app_lock";

    // ------------------------------------------------------------------ bucket viewer

    /**
     * Order 823: read-only A/B / feature-switch viewer.
     *
     * <p>Honest scope: X assigns experiment buckets on the server and
     * ships the resulting configuration; the client-side names of the
     * experiment/bucket are not exposed to piko (system-webview-ab
     * report §8). What piko can show truthfully is every flag value it
     * has observed, the effective value after piko overrides, and where
     * the override came from (user / patch preset / none).
     */
    public static final class BucketViewerAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaBatchMl.requireBatchEnabled()) return;
            List<FeatureSwitchStore.Entry> entries =
                    FeatureSwitchStore.shared().snapshot("");
            int userOverrides = 0;
            int patchOverrides = 0;
            int observed = 0;
            StringBuilder full = new StringBuilder();
            for (FeatureSwitchStore.Entry entry : entries) {
                if (entry.getObservedValue() != null) observed++;
                String source = "none";
                if (entry.hasUserOverride()) {
                    source = "user-override";
                    userOverrides++;
                } else if (entry.isOverridden()) {
                    source = "patch-preset";
                    patchOverrides++;
                }
                full.append(entry.getKey())
                        .append(" | type=").append(entry.getType())
                        .append(" | observed=").append(entry.getObservedValue())
                        .append(" | effective=").append(entry.getEffectiveValue())
                        .append(" | source=").append(source)
                        .append(entry.isNew() ? " | new" : "")
                        .append('\n');
            }
            String header = "Flags known to piko: " + entries.size()
                    + " (observed " + observed
                    + ", user overrides " + userOverrides
                    + ", patch presets " + patchOverrides + ").\n"
                    + "Experiment/bucket assignment happens on X's server; "
                    + "bucket names are not exposed on the client, so this "
                    + "viewer shows observed vs effective values and the "
                    + "override source. Read-only: nothing is changed.\n\n";
            String body = entries.isEmpty()
                    ? "No feature switches observed yet. Use the app, then reopen."
                    : full.toString();
            showTextDialog(activity, "A/B bucket viewer (read-only)",
                    header + truncate(body, 30000),
                    header + body);
        }
    }

    // ------------------------------------------------------------------ storage inventory

    /** Order 824: measure app storage; deletes nothing. */
    public static final class StorageInventoryAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaBatchMl.requireBatchEnabled()) return;
            Utils.showToastShort("Measuring storage…");
            Thread thread = new Thread(() -> {
                String report = storageReport(activity);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    showTextDialog(activity, "Storage inventory (read-only)",
                            report, report);
                });
            }, "piko-batch-storage");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static String storageReport(Context context) {
        StringBuilder out = new StringBuilder();
        out.append("Measured only — nothing was deleted.\n\n");
        appendDir(out, "Internal files", context.getFilesDir());
        appendDir(out, "Internal cache", context.getCacheDir());
        appendDir(out, "Code cache", context.getCodeCacheDir());
        appendDir(out, "No-backup files", context.getNoBackupFilesDir());
        appendDir(out, "External files", context.getExternalFilesDir(null));
        appendDir(out, "External cache", context.getExternalCacheDir());
        try {
            StatFs stat = new StatFs(context.getFilesDir().getAbsolutePath());
            out.append("\nDevice storage free: ")
                    .append(humanBytes(stat.getAvailableBytes()))
                    .append(" of ").append(humanBytes(stat.getTotalBytes()))
                    .append('\n');
        } catch (Throwable ignored) {
        }
        out.append("\nLargest entries in internal files:\n");
        appendLargest(out, context.getFilesDir());
        out.append("\nLargest entries in internal cache:\n");
        appendLargest(out, context.getCacheDir());
        return out.toString();
    }

    private static void appendDir(StringBuilder out, String label, @Nullable File dir) {
        if (dir == null) {
            out.append(label).append(": unavailable\n");
            return;
        }
        long[] stats = dirSize(dir, 200000);
        out.append(label).append(": ").append(humanBytes(stats[0]))
                .append(" (").append(stats[1]).append(" files");
        if (stats[2] > 0) out.append(", truncated");
        out.append(")\n  ").append(dir.getAbsolutePath()).append('\n');
    }

    /** Returns {bytes, fileCount, truncatedFlag}; bounded walk. */
    private static long[] dirSize(@Nullable File dir, int maxFiles) {
        long[] stats = new long[3];
        if (dir == null || !dir.exists()) return stats;
        List<File> stack = new ArrayList<>();
        stack.add(dir);
        while (!stack.isEmpty()) {
            File current = stack.remove(stack.size() - 1);
            File[] children = current.isDirectory() ? current.listFiles() : null;
            if (children == null) {
                if (current.isFile()) {
                    stats[0] += current.length();
                    stats[1]++;
                    if (stats[1] >= maxFiles) {
                        stats[2] = 1;
                        return stats;
                    }
                }
                continue;
            }
            for (File child : children) stack.add(child);
        }
        return stats;
    }

    private static void appendLargest(StringBuilder out, @Nullable File dir) {
        if (dir == null) {
            out.append("  unavailable\n");
            return;
        }
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) {
            out.append("  (empty)\n");
            return;
        }
        List<Object[]> sized = new ArrayList<>();
        for (File child : children) {
            long size = child.isDirectory()
                    ? dirSize(child, 50000)[0] : child.length();
            sized.add(new Object[]{child.getName(), size});
        }
        sized.sort(Comparator.comparingLong(row -> -((Long) row[1])));
        int shown = Math.min(15, sized.size());
        for (int i = 0; i < shown; i++) {
            out.append("  ").append(humanBytes((Long) sized.get(i)[1]))
                    .append("  ").append(sized.get(i)[0]).append('\n');
        }
        if (sized.size() > shown) {
            out.append("  …and ").append(sized.size() - shown).append(" more\n");
        }
    }

    static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(Locale.US, "%.1f %s", value, units[unit]);
    }

    // ------------------------------------------------------------------ soundboard

    /** Spaces chime raw resources named in the hidden-assets report. */
    private static final String[] CHIME_RAW_NAMES = {
            "spaces_chime_join",
            "spaces_chime_leave",
            "spaces_chime_request",
            "spaces_chime_request_granted",
    };

    private static final class SoundChoice {
        final String label;
        final int rawResId; // 0 when this is an asset
        @Nullable final String assetPath;

        SoundChoice(String label, int rawResId, @Nullable String assetPath) {
            this.label = label;
            this.rawResId = rawResId;
            this.assetPath = assetPath;
        }
    }

    /**
     * Order 825: play X's bundled Spaces chimes / assets/chimes files.
     * Sounds are resolved at runtime from the installed build; missing
     * ones are simply not listed, and nothing is extracted or copied.
     */
    public static final class SoundboardAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaBatchMl.requireBatchEnabled()) return;
            List<SoundChoice> choices = new ArrayList<>();
            for (String name : CHIME_RAW_NAMES) {
                int resId = activity.getResources().getIdentifier(
                        name, "raw", activity.getPackageName());
                if (resId != 0) choices.add(new SoundChoice(name, resId, null));
            }
            try {
                String[] assets = activity.getAssets().list("chimes");
                if (assets != null) {
                    for (String asset : assets) {
                        choices.add(new SoundChoice(
                                "chimes/" + asset, 0, "chimes/" + asset));
                    }
                }
            } catch (Throwable ignored) {
                // No assets/chimes in this build; raw chimes may still exist.
            }
            if (choices.isEmpty()) {
                Utils.showToastShort("No bundled chime sounds found in this X build");
                return;
            }
            String[] labels = new String[choices.size()];
            for (int i = 0; i < choices.size(); i++) labels[i] = choices.get(i).label;
            MediaPlayer[] player = new MediaPlayer[1];
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("Soundboard — bundled chimes")
                    .setItems(labels, (d, which) -> play(activity, choices.get(which), player))
                    .setNegativeButton("Close", null)
                    .create();
            dialog.setOnDismissListener(d -> releasePlayer(player));
            dialog.show();
        }
    }

    private static void play(Activity activity, SoundChoice choice, MediaPlayer[] holder) {
        releasePlayer(holder);
        try {
            MediaPlayer player = new MediaPlayer();
            if (choice.rawResId != 0) {
                AssetFileDescriptor descriptor = activity.getResources()
                        .openRawResourceFd(choice.rawResId);
                if (descriptor == null) throw new IllegalStateException("missing raw");
                player.setDataSource(descriptor.getFileDescriptor(),
                        descriptor.getStartOffset(), descriptor.getLength());
                descriptor.close();
            } else {
                AssetFileDescriptor descriptor =
                        activity.getAssets().openFd(choice.assetPath);
                player.setDataSource(descriptor.getFileDescriptor(),
                        descriptor.getStartOffset(), descriptor.getLength());
                descriptor.close();
            }
            player.setOnCompletionListener(MediaPlayer::release);
            player.prepare();
            player.start();
            holder[0] = player;
        } catch (Throwable failure) {
            Utils.showToastShort("Could not play " + choice.label);
        }
    }

    private static void releasePlayer(MediaPlayer[] holder) {
        if (holder[0] != null) {
            try {
                holder[0].release();
            } catch (Throwable ignored) {
            }
            holder[0] = null;
        }
    }

    // ------------------------------------------------------------------ playground

    /**
     * Order 826: offline mermaid / source playground.
     *
     * <p>The hidden-assets report found {@code assets/mermaid/
     * beautiful-mermaid.js} + {@code renderer.html} in X 12.53, but the
     * renderer's JS API contract is not verified from text dumps. This
     * playground therefore loads the bundled script (when present) into
     * its own sandboxed page and tries the known mermaid-style APIs
     * ({@code mermaid.render}, {@code BeautifulMermaid.renderMermaidSVG},
     * {@code renderMermaidSVG}); if none answers, the pasted source is
     * shown verbatim with an explicit notice instead of a fake render.
     * LaTeX has no verified bundled JS renderer (only a jlatexmath
     * mention and UI strings), so LaTeX/code is shown as source preview
     * only. Network is blocked and no JS bridge is exposed.
     */
    public static final class PlaygroundAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaBatchMl.requireBatchEnabled()) return;
            EditText input = new EditText(activity);
            input.setHint("graph TD\n  A[Start] --> B[End]");
            input.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            input.setMinLines(6);
            int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
            input.setPadding(pad, pad, pad, pad);
            new AlertDialog.Builder(activity)
                    .setTitle("Offline playground")
                    .setMessage("Paste mermaid to render with X's bundled offline "
                            + "renderer, or preview LaTeX/code source. Nothing "
                            + "leaves the device.")
                    .setView(input)
                    .setPositiveButton("Render mermaid", (dialog, which) ->
                            renderPlayground(activity, input.getText().toString(), true))
                    .setNeutralButton("Preview source", (dialog, which) ->
                            renderPlayground(activity, input.getText().toString(), false))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private static void renderPlayground(Activity activity, String source, boolean mermaid) {
        if (source.trim().isEmpty()) {
            Utils.showToastShort("Nothing to render");
            return;
        }
        String script = mermaid ? readAssetText(activity, "mermaid/beautiful-mermaid.js") : null;
        String html = playgroundHtml(source, script);
        WebView webView = new WebView(activity);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true; // Pasted text never navigates anywhere.
            }
        });
        webView.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null);
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.setContentView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dialog.setOnDismissListener(d -> {
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.destroy();
        });
        dialog.show();
        if (mermaid && script == null) {
            Utils.showToastShort("Bundled mermaid renderer not found; showing source");
        }
    }

    @Nullable
    private static String readAssetText(Activity activity, String path) {
        try (InputStream input = activity.getAssets().open(path)) {
            byte[] buffer = new byte[8192];
            StringBuilder out = new StringBuilder();
            int read;
            int total = 0;
            while ((read = input.read(buffer)) > 0) {
                total += read;
                if (total > 4 * 1024 * 1024) return null; // Refuse absurd bundles.
                out.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
            return out.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String playgroundHtml(String source, @Nullable String script) {
        String quotedSource = JSONObject.quote(source);
        StringBuilder html = new StringBuilder();
        html.append("<!doctype html><html><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<style>body{font-family:sans-serif;margin:16px;background:#fff;color:#111}")
                .append("pre{white-space:pre-wrap;word-break:break-word;background:#f4f4f4;")
                .append("padding:12px;border-radius:8px}svg{max-width:100%;height:auto}")
                .append(".note{color:#b00}</style></head><body>")
                .append("<div id=\"out\"></div><pre id=\"src\"></pre>")
                .append("<script>var SRC=").append(quotedSource).append(";")
                .append("document.getElementById('src').textContent=SRC;</script>");
        if (script != null) {
            // A literal closing tag inside the bundle must not end our page.
            html.append("<script>").append(script.replace("</script", "<\\/script"))
                    .append("</script>");
            html.append("<script>(async function(){var out=document.getElementById('out');")
                    .append("function note(t){var p=document.createElement('p');")
                    .append("p.className='note';p.textContent=t;out.appendChild(p);}")
                    .append("try{")
                    .append("if(window.mermaid&&mermaid.render){")
                    .append("if(mermaid.initialize)mermaid.initialize({startOnLoad:false,securityLevel:'strict'});")
                    .append("var r=await mermaid.render('piko-diagram',SRC);")
                    .append("out.innerHTML=(r&&r.svg)?r.svg:String(r);return;}")
                    .append("var api=window.BeautifulMermaid||window.beautifulMermaid||window;")
                    .append("var fn=api.renderMermaidSVG||api.renderMermaid||api.render;")
                    .append("if(fn){var svg=await fn.call(api,SRC);")
                    .append("out.innerHTML=String(svg);return;}")
                    .append("note('Bundled mermaid script loaded but its render API is "
                            + "not recognised in this X build; source shown below.');")
                    .append("}catch(e){note('Mermaid render failed: '+(e&&e.message?e.message:e));}")
                    .append("})();</script>");
        }
        html.append("</body></html>");
        return html.toString();
    }

    // ------------------------------------------------------------------ app lock

    private static final long RELOCK_AFTER_BACKGROUND_MS = 60_000;

    private static boolean appLockInstalled;
    private static boolean unlocked;
    private static long backgroundedAt;
    private static int startedActivities;
    private static boolean lockDialogShowing;
    private static boolean warnedNoDeviceCredential;

    /**
     * Installs the lifecycle hook once at app start (called from
     * MegaFeatures.init). The toggle is read on every resume, so
     * switching it needs no restart. Locking only ever shows a local
     * gate over X's own activities; it never touches the X session.
     */
    public static synchronized void initAppLock() {
        if (appLockInstalled) return;
        Context context = Utils.getContext();
        if (context == null) return;
        Context application = context.getApplicationContext();
        if (!(application instanceof Application)) return;
        appLockInstalled = true;
        ((Application) application).registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityCreated(Activity activity, @Nullable Bundle state) {
                    }

                    @Override
                    public void onActivityStarted(Activity activity) {
                        startedActivities++;
                    }

                    @Override
                    public void onActivityResumed(Activity activity) {
                        maybeLock(activity);
                    }

                    @Override
                    public void onActivityPaused(Activity activity) {
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                        startedActivities = Math.max(0, startedActivities - 1);
                        if (startedActivities == 0) {
                            backgroundedAt = System.currentTimeMillis();
                        }
                    }

                    @Override
                    public void onActivitySaveInstanceState(Activity activity, Bundle state) {
                    }

                    @Override
                    public void onActivityDestroyed(Activity activity) {
                    }
                });
    }

    private static boolean appLockEnabled() {
        return MegaFeatures.enabled(APP_LOCK_SETTING_ID, false);
    }

    private static void maybeLock(Activity activity) {
        if (!appLockEnabled()) {
            unlocked = false;
            return;
        }
        if (lockDialogShowing || activity.isFinishing() || activity.isDestroyed()) return;
        long now = System.currentTimeMillis();
        if (unlocked && backgroundedAt > 0
                && now - backgroundedAt > RELOCK_AFTER_BACKGROUND_MS) {
            unlocked = false;
        }
        if (!unlocked) showLockGate(activity);
    }

    /** Order 828: lock now / test the biometric gate immediately. */
    public static final class AppLockNowAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null) return;
            if (!appLockEnabled()) {
                Utils.showToastShort("Enable \"Biometric app-lock\" first");
                return;
            }
            unlocked = false;
            backgroundedAt = 0;
            showLockGate(activity);
        }
    }

    private static void showLockGate(Activity activity) {
        KeyguardManager keyguard =
                (KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
        if (keyguard == null || !keyguard.isDeviceSecure()) {
            // Fail open with a clear warning: locking with no device
            // credential enrolled would lock the user out for good.
            if (!warnedNoDeviceCredential) {
                warnedNoDeviceCredential = true;
                Utils.showToastShort("App-lock needs a device PIN/pattern/password "
                        + "or biometric enrolled; not locking");
            }
            unlocked = true;
            return;
        }
        // The activity can finish/detach between maybeLock's check and
        // show() (and AppLockNowAction never checked at all), which
        // makes show() throw BadTokenException on resume. A gate that
        // cannot be shown must not crash the app or wedge
        // lockDialogShowing=true forever: reset the flag and leave
        // unlocked=false so the next resume retries the gate.
        if (activity.isFinishing() || activity.isDestroyed()) return;
        try {
            lockDialogShowing = true;
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("X is locked")
                    .setMessage("Unlock with biometrics or your device credential.")
                    .setCancelable(false)
                    .setPositiveButton("Unlock", null)
                    .create();
            dialog.setOnShowListener(d -> {
                android.widget.Button unlock =
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                if (unlock != null) {
                    unlock.setOnClickListener(
                            view -> promptBiometric(activity, dialog));
                }
            });
            dialog.setOnDismissListener(d -> lockDialogShowing = false);
            dialog.show();
            promptBiometric(activity, dialog);
        } catch (Throwable ignored) {
            lockDialogShowing = false;
        }
    }

    private static void promptBiometric(Activity activity, AlertDialog dialog) {
        try {
            BiometricPrompt.Builder builder = new BiometricPrompt.Builder(activity)
                    .setTitle("Unlock X")
                    .setSubtitle("piko biometric app-lock");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                        android.hardware.biometrics.BiometricManager.Authenticators
                                .BIOMETRIC_WEAK
                                | android.hardware.biometrics.BiometricManager.Authenticators
                                .DEVICE_CREDENTIAL);
            } else {
                builder.setDeviceCredentialAllowed(true);
            }
            CancellationSignal cancellation = new CancellationSignal();
            builder.build().authenticate(cancellation,
                    new Handler(Looper.getMainLooper())::post,
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(
                                BiometricPrompt.AuthenticationResult result) {
                            unlocked = true;
                            backgroundedAt = 0;
                            dialog.dismiss();
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, CharSequence message) {
                            // Gate dialog stays up with its Unlock button;
                            // device credential is always an option, so a
                            // biometric failure is never a lockout.
                            Utils.showToastShort("Unlock failed: " + message);
                        }
                    });
        } catch (Throwable failure) {
            Utils.showToastShort("Biometric prompt unavailable: "
                    + failure.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ shared UI

    private static void showTextDialog(
            Activity activity, String title, String shownText, String copyText) {
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
        TextView view = new TextView(activity);
        view.setText(shownText);
        view.setTextIsSelectable(true);
        view.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(view);
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("Copy report", (dialog, which) ->
                        MegaBatchMl.copyText(activity, copyText))
                .setNegativeButton("Close", null)
                .show();
    }

    private static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars)
                + "\n…truncated in dialog; Copy report has the full text.";
    }
}
