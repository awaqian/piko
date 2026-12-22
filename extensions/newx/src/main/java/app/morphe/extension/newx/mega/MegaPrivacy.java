package app.morphe.extension.newx.mega;

import android.content.Context;
import android.net.Uri;
import android.provider.Settings;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.featureswitches.FeatureSwitchStore;
import app.morphe.extension.newx.swissprofile.SwissProfile;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

/**
 * Mega privacy pack (report items Q / R / S / AD + A) for the NewX extension.
 *
 * <ul>
 *   <li><b>Q</b> Swiss-privacy total: third-party/KYC host blocking, installed-apps
 *       upload blocking, language/device header normalisation, AdID header removal,
 *       tracking/address-book/analytics flag presets, per-install unique profile.</li>
 *   <li><b>R</b> WebView cage: X hosts are rewritten onto the Swiss relay, tracking
 *       hosts are blanked, UA is a generic Swiss Chrome UA and a JS shim forces
 *       {@code Europe/Zurich} / {@code de-CH}.</li>
 *   <li><b>S</b> Relay kill-switch, split-tunnel media marking and a leak log.</li>
 *   <li><b>AD</b> Permission diet: only the setting id lives here; the manifest
 *       changes are the coordinator's job.</li>
 *   <li><b>A</b> Anti-tracking preset: ad/analytics host blocking + flag presets,
 *       without the Q-only KYC/payment host blocking.</li>
 * </ul>
 *
 * <p><b>Interceptor ordering (coordinator):</b> install {@link #INTERCEPTOR}
 * <em>after</em> {@code SwissRelayAllHostsInterceptor} in the application
 * interceptor list. The kill-switch then only sees X hosts that the relay did
 * not rewrite (relay disabled or bypassed) and answers them with a synthetic
 * 503 instead of letting the phone IP reach X directly. For split-tunnel, the
 * relay interceptor (which runs first) must consult
 * {@link #MEGA_SPLIT_TUNNEL_MEDIA_DIRECT_SETTING_ID} itself and skip relaying
 * media hosts; this interceptor then stamps {@code X-Piko-Split-Direct: 1} on
 * those requests so downstream/network interceptors and the leak log can tell
 * intentional direct media from a leak. An incoming {@code X-Piko-Split-Direct}
 * header is always stripped unless this class set it, so the marker cannot be
 * spoofed by an earlier interceptor.
 *
 * <p>DM ghost (item F) deliberately does <em>not</em> live here.
 *
 * <p>Everything fails open on unexpected errors (the original request/page load
 * proceeds) except explicit block decisions, so a bug here cannot wedge the app.
 */
public final class MegaPrivacy {
    private MegaPrivacy() { }

    // ------------------------------------------------------------------ settings

    /** Q: Swiss-privacy total. Default on. */
    public static final String MEGA_SWISS_PRIVACY_SETTING_ID = "newx.advanced.mega_swiss_privacy";
    /** R: WebView Swiss cage. Default on. */
    public static final String MEGA_WEBVIEW_SWISS_SETTING_ID = "newx.advanced.mega_webview_swiss";
    /** A: anti-tracking/telemetry preset. Default on. */
    public static final String MEGA_ANTI_TRACKING_SETTING_ID = "newx.advanced.mega_anti_tracking";
    /** S: relay kill-switch (503 for direct X hosts). Default off. */
    public static final String MEGA_RELAY_KILLSWITCH_SETTING_ID = "newx.advanced.mega_relay_killswitch";
    /** S: split-tunnel, media (twimg) direct while API stays relayed. Default off. */
    public static final String MEGA_SPLIT_TUNNEL_MEDIA_DIRECT_SETTING_ID =
            "newx.advanced.mega_split_tunnel_media_direct";

    // Short aliases for the same ids.
    public static final String SETTING_MEGA_SWISS_PRIVACY = MEGA_SWISS_PRIVACY_SETTING_ID;
    public static final String SETTING_MEGA_WEBVIEW_SWISS = MEGA_WEBVIEW_SWISS_SETTING_ID;
    public static final String SETTING_MEGA_ANTI_TRACKING = MEGA_ANTI_TRACKING_SETTING_ID;
    public static final String SETTING_MEGA_RELAY_KILLSWITCH = MEGA_RELAY_KILLSWITCH_SETTING_ID;
    public static final String SETTING_MEGA_SPLIT_TUNNEL_MEDIA_DIRECT =
            MEGA_SPLIT_TUNNEL_MEDIA_DIRECT_SETTING_ID;

    public static final boolean DEFAULT_MEGA_SWISS_PRIVACY = true;
    public static final boolean DEFAULT_MEGA_WEBVIEW_SWISS = true;
    public static final boolean DEFAULT_MEGA_ANTI_TRACKING = true;
    public static final boolean DEFAULT_MEGA_RELAY_KILLSWITCH = false;
    public static final boolean DEFAULT_MEGA_SPLIT_TUNNEL_MEDIA_DIRECT = false;

    // ------------------------------------------------------------------ constants

    /** Same relay host as {@code SwissRelayAllHostsInterceptor}. */
    public static final String RELAY_HOST = "x-relay-ch.goldss1.workers.dev";
    /** Marker stamped on split-tunnel direct media requests. */
    public static final String SPLIT_DIRECT_HEADER = "X-Piko-Split-Direct";
    public static final String SWISS_LANGUAGE = "de-CH";
    public static final String SWISS_ACCEPT_LANGUAGE = "de-CH,de;q=0.9";
    public static final String SWISS_TIMEZONE = "Europe/Zurich";
    /** Generic device identity used for x-device-model / x-device-vendor and the WebView UA. */
    public static final String SWISS_DEVICE_MODEL = "SM-S918B";
    public static final String SWISS_DEVICE_VENDOR = "samsung";
    /** Generic Chrome-on-Android UA; locale is carried by headers/JS, not the UA. */
    public static final String SWISS_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; " + SWISS_DEVICE_MODEL + ") "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/126.0.0.0 Mobile Safari/537.36";

    /** Ad/analytics hosts blocked when Q or A is on (suffix match). */
    private static final String[] ANTI_TRACKING_DOMAINS = {
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "braze.com",
            "braze.eu",
            "mixpanel.com",
            "app-measurement.com",       // Firebase measurement
            "google-analytics.com",      // Firebase/GA measurement
            "firebase-measurement.com",
    };

    /**
     * Payment/KYC/fingerprint-adjacent hosts blocked only when Q is on.
     * Note: blocking hCaptcha can break login challenges that embed it;
     * that is the documented Q trade-off and why it is gated on Q alone.
     */
    private static final String[] SWISS_PRIVACY_ONLY_DOMAINS = {
            "stripe.com",
            "stripe.network",
            "plaid.com",
            "withpersona.com",
            "socure.com",
            "hcaptcha.com",
    };

    /**
     * Extra telemetry hosts blocked only when the catalog telemetry toggle
     * (765) is on: Braze/Datadog/Firebase/Grok-analytics/Scribe-adjacent
     * endpoints from the Leoo0x1 bundle list (GPL-3.0), reimplemented as
     * host blocking in our interceptor. Scribe itself rides x.com hosts,
     * so only its dedicated logging hosts are listed here.
     */
    private static final String[] TELEMETRY_EXTRA_DOMAINS = {
            "datadoghq.com",
            "datadoghq.eu",
            "browser-intake-datadoghq.com",
            "firebaseinstallations.googleapis.com",
            "firebaseremoteconfig.googleapis.com",
            "crashlytics.com",
            "sentry.io",
            "appsflyer.com",
            "amplitude.com",
            "segment.io",
            "segment.com",
    };

    public static boolean isTelemetryExtraEnabled() {
        return enabled("newx.advanced.mega_catalog_telemetry_extra", false);
    }

    private static final int MAX_INSPECTED_BODY_BYTES = 256 * 1024;
    private static final int LEAK_LOG_CAPACITY = 128;

    /** The interceptor instance the coordinator installs (after the Swiss relay). */
    public static final okhttp3.Interceptor INTERCEPTOR = Interceptor.INSTANCE;

    // ------------------------------------------------------------------ toggles

    /** Reads a boolean setting, returning {@code def} on any registry failure. */
    public static boolean enabled(String id, boolean def) {
        if (id == null) return def;
        try {
            return SettingsRegistry.getBooleanOrDefault(id, def);
        } catch (Throwable ignored) {
            return def;
        }
    }

    public static boolean isSwissPrivacyEnabled() {
        return enabled(MEGA_SWISS_PRIVACY_SETTING_ID, DEFAULT_MEGA_SWISS_PRIVACY);
    }

    public static boolean isWebViewSwissEnabled() {
        return enabled(MEGA_WEBVIEW_SWISS_SETTING_ID, DEFAULT_MEGA_WEBVIEW_SWISS);
    }

    public static boolean isAntiTrackingEnabled() {
        return enabled(MEGA_ANTI_TRACKING_SETTING_ID, DEFAULT_MEGA_ANTI_TRACKING);
    }

    public static boolean isRelayKillSwitchEnabled() {
        return enabled(MEGA_RELAY_KILLSWITCH_SETTING_ID, DEFAULT_MEGA_RELAY_KILLSWITCH);
    }

    public static boolean isSplitTunnelMediaDirectEnabled() {
        return enabled(MEGA_SPLIT_TUNNEL_MEDIA_DIRECT_SETTING_ID,
                DEFAULT_MEGA_SPLIT_TUNNEL_MEDIA_DIRECT);
    }

    // ------------------------------------------------------------------ init / flags

    private static volatile boolean flagsRegistered;
    private static volatile Context appContext;

    /**
     * Registers the Q/A flag presets (ad tracking, analytics logging and
     * address-book live sync off) as patch overrides. User overrides in
     * FeatureSwitchStore still win over these.
     *
     * <p>Safe to call repeatedly: once registration has been attempted it is
     * never attempted again in this process, because
     * {@code registerPatchOverride} throws on a conflicting re-registration.
     * If Q and A are both off nothing is registered and a later call (after
     * the user enables one) can still register. Turning Q/A off after
     * registration does not unregister the presets; that needs a restart.
     */
    public static void init() {
        if (flagsRegistered) return;
        if (!isSwissPrivacyEnabled() && !isAntiTrackingEnabled()) return;
        synchronized (MegaPrivacy.class) {
            if (flagsRegistered) return;
            registerFlagQuietly("ad_tracking_enabled");
            registerFlagQuietly("is_analytics_logging_enabled");
            registerFlagQuietly("address_book_live_sync_enabled");
            flagsRegistered = true;
        }
    }

    /**
     * {@link #init()} plus capturing an application context so the unique
     * profile can be seeded from the Android ID. Call from
     * {@code Application.onCreate()} before any SwissProfile getter is used.
     */
    public static void init(Context context) {
        captureContext(context);
        init();
    }

    private static void registerFlagQuietly(String key) {
        try {
            FeatureSwitchStore.registerPatchOverride(key, false);
        } catch (Throwable conflict) {
            // Another preset already registered a different value; keep theirs.
            recordLeak("flag-override-conflict", key);
        }
    }

    private static void captureContext(Context context) {
        if (context == null || appContext != null) return;
        try {
            Context app = context.getApplicationContext();
            appContext = app != null ? app : context;
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ host helpers

    private static String lowerHost(String host) {
        return host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean hostMatches(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    /** X-owned hosts, same definition as {@code SwissRelayAllHostsInterceptor}. */
    public static boolean isXHost(String host) {
        String h = lowerHost(host);
        return hostMatches(h, "x.com")
                || hostMatches(h, "twitter.com")
                || hostMatches(h, "twimg.com");
    }

    public static boolean isRelayHost(String host) {
        return RELAY_HOST.equals(lowerHost(host));
    }

    /** Media CDN hosts eligible for split-tunnel direct (DM blob host ton.* excluded). */
    public static boolean isMediaHost(String host) {
        String h = lowerHost(host);
        return hostMatches(h, "pbs.twimg.com")
                || hostMatches(h, "video.twimg.com")
                || hostMatches(h, "abs.twimg.com");
    }

    /**
     * Whether {@code host} is blocked under the current Q/A toggles.
     * Anti-tracking domains need Q or A; payment/KYC/hCaptcha domains need Q.
     */
    public static boolean isTrackingHost(String host) {
        String h = lowerHost(host);
        if (h.isEmpty()) return false;
        if (isSwissPrivacyEnabled() || isAntiTrackingEnabled()) {
            for (String domain : ANTI_TRACKING_DOMAINS) {
                if (hostMatches(h, domain)) return true;
            }
        }
        if (isTelemetryExtraEnabled()) {
            for (String domain : TELEMETRY_EXTRA_DOMAINS) {
                if (hostMatches(h, domain)) return true;
            }
        }
        if (isSwissPrivacyEnabled()) {
            for (String domain : SWISS_PRIVACY_ONLY_DOMAINS) {
                if (hostMatches(h, domain)) return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ leak log (S)

    private static final Deque<String> LEAK_LOG = new ArrayDeque<>();

    /** Records one leak/block event. Host and action only; never URLs or values. */
    public static void recordLeak(String action, String host) {
        try {
            String line = System.currentTimeMillis() + " " + action + " " + lowerHost(host);
            synchronized (LEAK_LOG) {
                LEAK_LOG.addLast(line);
                while (LEAK_LOG.size() > LEAK_LOG_CAPACITY) {
                    LEAK_LOG.pollFirst();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Ring-buffer report of blocked/leaked events, oldest first. */
    public static String leakReport() {
        synchronized (LEAK_LOG) {
            if (LEAK_LOG.isEmpty()) return "MegaPrivacy leak log: empty";
            StringBuilder out = new StringBuilder("MegaPrivacy leak log (")
                    .append(LEAK_LOG.size()).append(" events):");
            for (String line : LEAK_LOG) {
                out.append('\n').append(line);
            }
            return out.toString();
        }
    }

    public static void clearLeakLog() {
        synchronized (LEAK_LOG) {
            LEAK_LOG.clear();
        }
    }

    // ------------------------------------------------------------------ interceptor

    /**
     * OkHttp application interceptor implementing Q/A/S on the wire.
     * Install after {@code SwissRelayAllHostsInterceptor}; see class docs.
     */
    public static final class Interceptor implements okhttp3.Interceptor {
        public static final Interceptor INSTANCE = new Interceptor();

        public Interceptor() { }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request req = chain.request();
            boolean swiss = isSwissPrivacyEnabled();
            boolean antiTracking = isAntiTrackingEnabled();
            boolean killSwitch = isRelayKillSwitchEnabled();
            boolean splitTunnel = isSplitTunnelMediaDirectEnabled();
            if (!swiss && !antiTracking && !killSwitch && !splitTunnel
                    && !isTelemetryExtraEnabled()) {
                return chain.proceed(req);
            }

            String host = "";
            try {
                HttpUrl url = req.url();
                if (url != null) host = lowerHost(url.host());
            } catch (Throwable ignored) {
            }

            // 1) Third-party / tracking hosts: synthetic 204, request never leaves.
            if ((swiss || antiTracking || isTelemetryExtraEnabled()) && isTrackingHost(host)) {
                recordLeak("blocked-tracking-host", host);
                return synthetic(req, 204, "No Content", "", "text/plain");
            }

            // 2) Installed-apps upload (GraphQL WriteUserInstalledApps): synthetic
            //    200 so the worker treats it as done instead of retrying.
            if ((swiss || antiTracking) && isInstalledAppsUpload(req)) {
                recordLeak("blocked-installed-apps-upload", host);
                return synthetic(req, 200, "OK",
                        "{\"data\":{\"write_user_installed_apps\":null}}",
                        "application/json");
            }

            boolean xHost = isXHost(host);
            boolean relayHost = isRelayHost(host);
            boolean mediaHost = isMediaHost(host);

            // 3) S kill-switch: because MegaPrivacy runs BEFORE
            //    SwissRelayAllHostsInterceptor (so X auth runs before URL
            //    rewrite), only fail closed here when relay-all-hosts is OFF.
            //    When relay-all-hosts is ON, SwissNetworkInterceptor enforces
            //    the real kill-switch at the network layer AFTER the relay.
            boolean relayAllOn = false;
            try {
                relayAllOn = SwissProfile.isRelayAllHostsEnabled();
            } catch (Throwable ignored) { }
            if (killSwitch && xHost && !relayHost && !relayAllOn) {
                recordLeak("killswitch-direct-x-host", host);
                return synthetic(req, 503, "Service Unavailable",
                        "{\"error\":\"piko relay kill-switch: direct X host blocked\"}",
                        "application/json");
            }

            // 4) Header normalisation / marking.
            Request outgoing = req;
            try {
                Request.Builder builder = null;

                if (swiss || antiTracking) {
                    // Advertising ID never leaves the device.
                    if (req.header("X-Twitter-Client-Device-Ad-Id") != null) {
                        builder = ensureBuilder(req, builder);
                        builder.removeHeader("X-Twitter-Client-Device-Ad-Id");
                    }
                }
                if (swiss) {
                    builder = replaceHeaderIfPresent(req, builder,
                            "Accept-Language", SWISS_ACCEPT_LANGUAGE);
                    builder = replaceHeaderIfPresent(req, builder,
                            "X-Twitter-Client-Language", SWISS_LANGUAGE);
                    builder = replaceHeaderIfPresent(req, builder,
                            "x-app-language", SWISS_LANGUAGE);
                    builder = replaceHeaderIfPresent(req, builder,
                            "X-Device-Accept-Language", SWISS_ACCEPT_LANGUAGE);
                    builder = replaceHeaderIfPresent(req, builder,
                            "x-app-timezone", SWISS_TIMEZONE);
                    builder = replaceHeaderIfPresent(req, builder,
                            "x-device-model", SWISS_DEVICE_MODEL);
                    builder = replaceHeaderIfPresent(req, builder,
                            "x-device-vendor", SWISS_DEVICE_VENDOR);
                }

                // Split-tunnel marker: strip any incoming value, set our own
                // only for media hosts while the toggle is on.
                boolean markSplit = splitTunnel && mediaHost && !relayHost;
                if (req.header(SPLIT_DIRECT_HEADER) != null || markSplit) {
                    builder = ensureBuilder(req, builder);
                    builder.removeHeader(SPLIT_DIRECT_HEADER);
                    if (markSplit) builder.header(SPLIT_DIRECT_HEADER, "1");
                }

                if (builder != null) outgoing = builder.build();

                if (markSplit) {
                    recordLeak("split-direct-media", host);
                } else if (xHost && !relayHost && !relayAllOn) {
                    // Only log here when relay-all-hosts is OFF; otherwise the
                    // relay interceptor runs after us and rewrites the host.
                    recordLeak("direct-x-host", host);
                }
            } catch (Throwable ignored) {
                outgoing = req;
            }

            return chain.proceed(outgoing);
        }

        private static Request.Builder ensureBuilder(Request req, Request.Builder builder) {
            return builder != null ? builder : req.newBuilder();
        }

        private static Request.Builder replaceHeaderIfPresent(
                Request req, Request.Builder builder, String name, String value) {
            String current = req.header(name);
            if (current != null && !value.equals(current)) {
                builder = ensureBuilder(req, builder);
                builder.header(name, value);
            }
            return builder;
        }

        private static Response synthetic(
                Request req, int code, String message, String body, String contentType) {
            return new Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(message)
                    .body(ResponseBody.create(body, MediaType.get(contentType)))
                    .build();
        }

        /**
         * Detects the GraphQL {@code WriteUserInstalledApps} mutation from the
         * URL or a bounded slice of a repeatable-looking POST body. Bodies with
         * unknown or oversized length are not read, so streaming/one-shot
         * uploads are never consumed or buffered whole.
         */
        private static boolean isInstalledAppsUpload(Request req) {
            try {
                HttpUrl url = req.url();
                if (url != null) {
                    String path = url.encodedPath();
                    String query = url.encodedQuery();
                    if ((path != null && path.contains("WriteUserInstalledApps"))
                            || (query != null && query.contains("WriteUserInstalledApps"))) {
                        return true;
                    }
                }
                if (!"POST".equalsIgnoreCase(req.method())) return false;
                RequestBody body = req.body();
                if (body == null) return false;
                long length = body.contentLength();
                if (length <= 0 || length > MAX_INSPECTED_BODY_BYTES) return false;
                MediaType type = body.contentType();
                if (type != null) {
                    String typeName = String.valueOf(type).toLowerCase(Locale.ROOT);
                    if (!typeName.contains("json") && !typeName.contains("text")
                            && !typeName.contains("graphql")
                            && !typeName.contains("form")) {
                        return false;
                    }
                }
                Buffer buffer = new Buffer();
                body.writeTo(buffer);
                long toRead = Math.min(buffer.size(), MAX_INSPECTED_BODY_BYTES);
                if (toRead <= 0) return false;
                return buffer.readUtf8(toRead).contains("WriteUserInstalledApps");
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    // ------------------------------------------------------------------ WebView (R)

    /** Generic Swiss Chrome UA when R is on; the original UA otherwise. */
    public static String userAgent(String original) {
        return isWebViewSwissEnabled() ? SWISS_USER_AGENT : original;
    }

    /**
     * Receiver-first replacement for {@code WebSettings.setUserAgentString}:
     * the patch swaps the invoke-virtual for an invoke-static to this method,
     * which forces the Swiss UA while R is on and passes the value through
     * untouched while R is off.
     */
    public static void setUserAgentString(WebSettings settings, String ua) {
        if (settings == null) return;
        try {
            settings.setUserAgentString(userAgent(ua));
        } catch (Throwable ignored) {
        }
    }

    /**
     * JS shim forcing Europe/Zurich + de-CH. {@link #loadUrl} evaluates it
     * before loading, but JS injected into the previous page does not survive
     * navigation; the coordinator should also call this from a
     * {@code WebViewClient.onPageStarted} hook for full coverage. Idempotent.
     */
    /** Call from WebViewClient.onPageStarted so the Swiss JS shim survives navigation. */
    public static void onPageStarted(WebView webView, String url) {
        if (webView == null || !isWebViewSwissEnabled()) return;
        try {
            captureContext(webView.getContext());
        } catch (Throwable ignored) { }
        injectSwissJs(webView);
    }

    public static void injectSwissJs(WebView webView) {
        if (webView == null || !isWebViewSwissEnabled()) return;
        try {
            webView.evaluateJavascript(SWISS_JS, null);
        } catch (Throwable ignored) {
        }
    }

    private static final String SWISS_JS =
            "(function(){try{"
            + "if(window.__pikoMegaSwiss)return;window.__pikoMegaSwiss=1;"
            + "try{Object.defineProperty(navigator,'language',{get:function(){return 'de-CH';}});}catch(e){}"
            + "try{Object.defineProperty(navigator,'languages',{get:function(){return ['de-CH','de'];}});}catch(e){}"
            + "var OrigDTF=Intl.DateTimeFormat;"
            + "function SwissDTF(locales,options){"
            + "options=Object.assign({},options||{});"
            + "if(!options.timeZone)options.timeZone='Europe/Zurich';"
            + "return new OrigDTF(locales||'de-CH',options);}"
            + "SwissDTF.prototype=OrigDTF.prototype;"
            + "SwissDTF.supportedLocalesOf=OrigDTF.supportedLocalesOf;"
            + "try{Intl.DateTimeFormat=SwissDTF;}catch(e){}"
            + "try{var ro=OrigDTF.prototype.resolvedOptions;"
            + "OrigDTF.prototype.resolvedOptions=function(){var o=ro.call(this);"
            + "try{o.timeZone='Europe/Zurich';o.locale='de-CH';}catch(e){}return o;};}catch(e){}"
            + "}catch(e){}})();";

    /** Receiver-first replacement for {@code WebView.loadUrl(String)}. */
    public static void loadUrl(WebView webView, String url) {
        loadUrl(webView, url, null);
    }

    /**
     * Receiver-first replacement for {@code WebView.loadUrl(String, Map)}.
     * While R is on: tracking hosts load {@code about:blank}, X hosts are
     * rewritten to the path-encoded relay form
     * {@code https://x-relay-ch.goldss1.workers.dev/__relay/<host><path>} with
     * relay headers, other hosts load directly (recorded in the leak log).
     * The Swiss UA and JS shim are applied before every load.
     */
    public static void loadUrl(WebView webView, String url, Map<String, String> headers) {
        if (webView == null || url == null) return;
        try {
            captureContext(webView.getContext());
        } catch (Throwable ignored) {
        }

        if (!isWebViewSwissEnabled()) {
            loadPlain(webView, url, headers);
            return;
        }

        String host = "";
        String scheme = "";
        try {
            Uri uri = Uri.parse(url);
            host = lowerHost(uri.getHost());
            scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
        }

        // Non-web schemes (about:, data:, javascript:, blob:) pass through.
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            loadPlain(webView, url, headers);
            return;
        }

        try {
            setUserAgentString(webView.getSettings(), null);
        } catch (Throwable ignored) {
        }
        injectSwissJs(webView);

        if (isTrackingHost(host)) {
            recordLeak("blocked-webview-tracking-host", host);
            loadPlain(webView, "about:blank", null);
            return;
        }

        Map<String, String> outgoingHeaders = new HashMap<>();
        if (headers != null) outgoingHeaders.putAll(headers);
        outgoingHeaders.put("Accept-Language", SWISS_ACCEPT_LANGUAGE);
        outgoingHeaders.remove("X-Twitter-Client-Device-Ad-Id");

        // Login exception: WebView login/auth/onboarding URLs load direct,
        // never through the relay (in-page navigation after load is not
        // covered by this hook). Relay headers are stripped.
        boolean loginUrl = false;
        try {
            loginUrl = app.morphe.extension.newx.swissprofile
                    .SwissRelayAllHostsInterceptor.isLoginUrl(
                            host, Uri.parse(url).getEncodedPath());
        } catch (Throwable ignored) { }
        if (loginUrl && isXHost(host) && !isRelayHost(host)) {
            outgoingHeaders.remove("X-Relay-Target-Host");
            outgoingHeaders.remove("X-Relay-Mode");
            recordLeak("webview-login-direct-x-host", host);
            loadPlain(webView, url, outgoingHeaders);
            return;
        }

        if (isXHost(host) && !isRelayHost(host)) {
            String relayUrl = relayWebUrl(url, host);
            if (relayUrl != null) {
                outgoingHeaders.put("X-Relay-Target-Host", host);
                try {
                    outgoingHeaders.put("X-Relay-Mode", SwissProfile.relayModeHeader());
                } catch (Throwable ignored) {
                    outgoingHeaders.put("X-Relay-Mode", "direct");
                }
                recordLeak("webview-relayed-x-host", host);
                loadPlain(webView, relayUrl, outgoingHeaders);
                return;
            }
        }

        if (!isRelayHost(host)) {
            recordLeak("webview-direct-host", host);
        }
        loadPlain(webView, url, outgoingHeaders);
    }

    private static void loadPlain(WebView webView, String url, Map<String, String> headers) {
        try {
            if (headers == null || headers.isEmpty()) {
                webView.loadUrl(url);
            } else {
                webView.loadUrl(url, headers);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Path-encoded relay URL preserving encoded path/query/fragment, or null. */
    private static String relayWebUrl(String url, String host) {
        try {
            Uri uri = Uri.parse(url);
            String path = uri.getEncodedPath();
            if (path == null || path.isEmpty()) path = "/";
            // Explicit mode prefix: /direct = Worker murni (default, no
            // Proton), /proton only on explicit opt-in.
            String modePrefix = "/direct";
            try {
                modePrefix = "proton".equals(SwissProfile.relayModeHeader()) ? "/proton" : "/direct";
            } catch (Throwable ignored) { }
            StringBuilder out = new StringBuilder("https://")
                    .append(RELAY_HOST).append(modePrefix).append("/__relay/").append(host).append(path);
            String query = uri.getEncodedQuery();
            if (query != null && !query.isEmpty()) out.append('?').append(query);
            String fragment = uri.getEncodedFragment();
            if (fragment != null && !fragment.isEmpty()) out.append('#').append(fragment);
            return out.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------ unique profile (Q)

    private static volatile byte[] cachedMasterSeed;

    /**
     * Per-install unique Swiss mobile number ({@code +417x} + 7 digits),
     * deterministic for this installation instead of the shared constant.
     * The value is never logged.
     */
    public static String uniquePhone() {
        byte[] hash = seedFor("phone");
        String[] prefixes = {"76", "77", "78", "79"};
        String prefix = prefixes[(hash[0] & 0xff) % prefixes.length];
        return "+41" + prefix + digits(hash, 1, 7);
    }

    /**
     * Per-install unique Swisscom ICCID (19 digits, Luhn check digit),
     * deterministic for this installation. The value is never logged.
     */
    public static String uniqueIccid() {
        byte[] hash = seedFor("iccid");
        String payload = "894101" + digits(hash, 0, 12); // 18 digits
        return payload + luhnCheckDigit(payload);
    }

    /**
     * Per-install unique coordinates jittered deterministically around Zurich
     * (within roughly +/-3 km), as {@code {latitude, longitude}}.
     * The values are never logged.
     */
    public static double[] uniqueCoords() {
        byte[] hash = seedFor("coords");
        double lat = 47.3769 + (fraction(hash, 0) - 0.5) * 0.06;
        double lon = 8.5417 + (fraction(hash, 4) - 0.5) * 0.08;
        return new double[]{lat, lon};
    }

    private static String digits(byte[] hash, int offset, int count) {
        StringBuilder out = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            out.append((char) ('0' + (hash[(offset + i) % hash.length] & 0xff) % 10));
        }
        return out.toString();
    }

    private static double fraction(byte[] hash, int offset) {
        long value = 0;
        for (int i = 0; i < 4; i++) {
            value = (value << 8) | (hash[(offset + i) % hash.length] & 0xffL);
        }
        return value / 4294967296.0; // 2^32
    }

    private static int luhnCheckDigit(String payload) {
        int sum = 0;
        boolean doubleDigit = true; // rightmost payload digit is doubled
        for (int i = payload.length() - 1; i >= 0; i--) {
            int digit = payload.charAt(i) - '0';
            if (doubleDigit) {
                digit *= 2;
                if (digit > 9) digit -= 9;
            }
            sum += digit;
            doubleDigit = !doubleDigit;
        }
        return (10 - (sum % 10)) % 10;
    }

    /** Purpose-separated hash stream so phone/ICCID/coords are not trivially linked. */
    private static byte[] seedFor(String purpose) {
        byte[] master = masterSeed();
        return sha256(("piko-mega-privacy-v1:" + purpose + ":").getBytes(StandardCharsets.UTF_8),
                master);
    }

    /**
     * Hash of the Android ID. The raw id is never stored or logged. When no
     * context is available yet a fixed fallback seed is used (and not cached,
     * so a later {@link #init(Context)} still uniquifies the profile).
     */
    private static byte[] masterSeed() {
        byte[] cached = cachedMasterSeed;
        if (cached != null) return cached;
        String androidId = readAndroidId();
        if (androidId == null || androidId.isEmpty()) {
            return sha256("piko-mega-privacy-v1:fallback".getBytes(StandardCharsets.UTF_8), null);
        }
        byte[] seed = sha256("piko-mega-privacy-v1:android-id:".getBytes(StandardCharsets.UTF_8),
                androidId.getBytes(StandardCharsets.UTF_8));
        cachedMasterSeed = seed;
        return seed;
    }

    private static String readAndroidId() {
        try {
            Context context = appContext;
            if (context == null) {
                // No context was handed to init(); ask the framework for the
                // current Application reflectively (hidden API, app process only).
                Object application = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication")
                        .invoke(null);
                if (application instanceof Context) {
                    captureContext((Context) application);
                    context = appContext;
                }
            }
            if (context == null) return null;
            return Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] sha256(byte[] first, byte[] second) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(first);
            if (second != null) digest.update(second);
            return digest.digest();
        } catch (Throwable ignored) {
            // SHA-256 is guaranteed on Android; deterministic fallback just in case.
            byte[] out = new byte[32];
            for (int i = 0; i < out.length; i++) {
                int a = first.length == 0 ? 0 : first[i % first.length];
                int b = second == null || second.length == 0 ? 0 : second[i % second.length];
                out[i] = (byte) (a * 31 + b + i);
            }
            return out;
        }
    }
}
