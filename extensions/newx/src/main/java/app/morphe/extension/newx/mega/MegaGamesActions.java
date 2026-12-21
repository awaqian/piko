/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.mega;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import app.morphe.extension.crimera.settings.SettingsActionHandler;
import app.morphe.extension.shared.Utils;

/**
 * AB games entry point (Advanced order 752), gated by the AB toggle
 * (order 718).
 *
 * <p>There is no games feature-switch in X 12.53 (checked the bundled
 * {@code res/raw/feature_switch_manifest}: 1510 flags, none for x-games),
 * so there is no flag preset to open. The games themselves are real and
 * fully local: {@code assets/x-games/manifest.json} lists 8 self-contained
 * HTML5 games (Booster Catch, Starship Launch, Rover Run, Moonbase
 * Defense, Starfactory, Starlink Train, Mars Survey, Orbit Sweep), each a
 * canvas game with its own xg-kit.js/css and no network dependency. This
 * action reads that manifest from the APK assets at runtime (so the list
 * always matches the installed X build) and plays the chosen game in a
 * full-screen WebView loaded from {@code file:///android_asset/x-games/},
 * with the {@code window.XGamesHaptics.postMessage(name)} bridge the kit
 * expects. Scores persist through the kit's localStorage store, hence DOM
 * storage. This class lives in the mega package, which the mega patch
 * excludes from its WebView loadUrl redirect, so game pages are never
 * routed through the Swiss WebView cage.
 */
public final class MegaGamesActions {
    private MegaGamesActions() {
    }

    private static final String GAMES_MANIFEST_ASSET = "x-games/manifest.json";
    private static final String GAMES_ASSET_BASE = "file:///android_asset/x-games/";

    private static final class Game {
        final String title;
        final String subtitle;
        final String entry;

        Game(String title, String subtitle, String entry) {
            this.title = title;
            this.subtitle = subtitle;
            this.entry = entry;
        }
    }

    /** Games listed by the installed build's own x-games manifest. */
    static List<Game> bundledGames(Activity activity) {
        List<Game> games = new ArrayList<>();
        try (InputStream input = activity.getAssets().open(GAMES_MANIFEST_ASSET)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            JSONObject root = new JSONObject(buffer.toString(StandardCharsets.UTF_8.name()));
            JSONArray entries = root.optJSONArray("games");
            if (entries == null) return games;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                String path = entry.optString("entry", "");
                // Only ever load pages from the bundled x-games assets.
                if (path.isEmpty() || path.contains("..") || path.contains("://")) continue;
                games.add(new Game(
                        entry.optString("title", path),
                        entry.optString("subtitle", ""),
                        path));
            }
        } catch (Throwable ignored) {
            // No x-games in this build; caller reports it honestly.
        }
        return games;
    }

    /** Order 752 (AB): list and play X's bundled offline games. */
    public static final class XGamesAction implements SettingsActionHandler {
        @Override
        public void run(Activity activity) {
            if (activity == null || !MegaCosmeticsActions.requireAbEnabled()) return;
            List<Game> games = bundledGames(activity);
            if (games.isEmpty()) {
                Utils.showToastShort("No bundled x-games found in this X build");
                return;
            }
            String[] labels = new String[games.size()];
            for (int i = 0; i < games.size(); i++) {
                Game game = games.get(i);
                labels[i] = game.subtitle.isEmpty()
                        ? game.title : game.title + "\n" + game.subtitle;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("X games (AB) — offline, bundled in X")
                    .setItems(labels, (dialog, which) -> play(activity, games.get(which)))
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    private static void play(Activity activity, Game game) {
        WebView webView = new WebView(activity);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        // Games are local assets only; never let a game page reach the network
        // through this WebView or load content from other origins.
        settings.setBlockNetworkLoads(true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return url == null || !url.startsWith(GAMES_ASSET_BASE);
            }
        });
        webView.addJavascriptInterface(new HapticsBridge(activity), "XGamesHaptics");
        webView.loadUrl(GAMES_ASSET_BASE + game.entry);

        Dialog dialog = new Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.setContentView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
        dialog.setOnDismissListener(d -> {
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.destroy();
        });
        dialog.show();
    }

    /** {@code window.XGamesHaptics.postMessage(name)} as used by xg-kit.js. */
    private static final class HapticsBridge {
        private final Context context;

        HapticsBridge(Context context) {
            this.context = context.getApplicationContext();
        }

        @JavascriptInterface
        public void postMessage(String name) {
            long[] pattern;
            if ("confirm".equals(name)) pattern = new long[]{0, 15, 40, 15};
            else if ("reject".equals(name)) pattern = new long[]{0, 40, 60, 80};
            else if ("heavy".equals(name)) pattern = new long[]{0, 30};
            else pattern = new long[]{0, 8}; // tick and anything unknown
            try {
                Vibrator vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
                if (vibrator == null || !vibrator.hasVibrator()) return;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
                } else {
                    vibrator.vibrate(pattern, -1);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }
}
