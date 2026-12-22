package app.morphe.extension.newx.swissprofile;

import java.io.IOException;
import java.util.Locale;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * OkHttp APPLICATION interceptor (URL rewrite must happen before the network
 * layer) that sends every X host through the Swiss relay instead of only
 * the API hosts the Bypass withheld
 * patch rewrites. Requests are rewritten to the path-encoded relay form
 * {@code https://x-relay-ch.goldss1.workers.dev/__relay/<original-host>/<path>}
 * with {@code X-Relay-Mode: direct} (Worker murni, Cloudflare egress only,
 * default, no Proton) or {@code X-Relay-Mode: proton} (Worker + Proton
 * Swiss, explicit opt-in only) per
 * the relay mode toggle, so the phone IP never reaches X on OkHttp paths.
 *
 * <p>Already-relayed requests (Bypass withheld) only get the selected mode
 * header ensured. Absolute redirect {@code Location} headers pointing at X
 * hosts are rewritten onto the relay as a second layer; the Worker does the
 * same for redirects OkHttp follows internally.
 *
 * <p>Login exception (order 2026-12-22): the relay is NOT active during
 * login. Login/onboarding/auth/verification requests and API requests made
 * before a user session exists (no {@code auth_token} cookie and no OAuth
 * session header; the app Bearer token alone is not a login) go direct,
 * marked {@link #LOGIN_DIRECT_HEADER} so the network-layer kill-switch
 * exempts them. Once requests carry the user session, relaying resumes
 * with the unchanged defaults (relay ON, Worker murni/direct, Proton
 * opt-in only). This interceptor stays last, after X auth, so the session
 * headers it inspects are already present.
 *
 * <p>Not covered: WebView traffic (login URLs are exempted in
 * MegaPrivacy.loadUrl; in-page navigation is not) and Google/passkey
 * hosts, which do not go through OkHttp.
 */
public final class SwissRelayAllHostsInterceptor implements Interceptor {
    public static final SwissRelayAllHostsInterceptor INSTANCE = new SwissRelayAllHostsInterceptor();

    static final String RELAY_HOST = "x-relay-ch.goldss1.workers.dev";

    /** Marker set on login-direct requests; stripped at the network layer. */
    public static final String LOGIN_DIRECT_HEADER = "X-Piko-Login-Direct";

    private SwissRelayAllHostsInterceptor() {
    }

    static boolean isXHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("x.com") || h.endsWith(".x.com")
                || h.equals("twitter.com") || h.endsWith(".twitter.com")
                || h.equals("twimg.com") || h.endsWith(".twimg.com");
    }

    /**
     * True when the request carries a logged-in user session. Runs after X
     * auth (this interceptor is last), so session headers are present:
     * {@code auth_token} cookie (GraphQL/session calls) or an OAuth session
     * ({@code Authorization: OAuth ...oauth_token...} /
     * {@code x-twitter-auth-type: OAuth2Session}). The app-only Bearer token
     * and a guest token deliberately do NOT count: they are what the login
     * flow itself uses before any account is signed in.
     */
    static boolean hasUserAuth(Request req) {
        try {
            String cookie = req.header("Cookie");
            if (cookie != null) {
                for (String part : cookie.split(";")) {
                    String kv = part.trim();
                    if (kv.startsWith("auth_token=")
                            && kv.length() > "auth_token=".length()) {
                        return true;
                    }
                }
            }
            String auth = req.header("Authorization");
            if (auth != null) {
                String a = auth.trim().toLowerCase(Locale.ROOT);
                if (a.startsWith("oauth ") || a.contains("oauth_token=")) return true;
            }
            String authType = req.header("x-twitter-auth-type");
            if (authType != null) {
                String t = authType.trim().toLowerCase(Locale.ROOT);
                if (t.contains("oauth2session") || t.equals("oauth2")) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /**
     * Login-flow URL shape: the onboarding host jf.x.com, or a path segment
     * naming login/onboarding/oauth/guest/authentication/verification.
     * Segment-exact matching avoids false hits inside GraphQL operation
     * names. Also used for WebView login URLs (no headers to inspect).
     */
    public static boolean isLoginUrl(String host, String encodedPath) {
        if (host != null && host.toLowerCase(Locale.ROOT).equals("jf.x.com")) {
            return true;
        }
        if (encodedPath == null) return false;
        for (String seg : encodedPath.toLowerCase(Locale.ROOT).split("/")) {
            switch (seg) {
                case "login":
                case "onboarding":
                case "oauth":
                case "oauth2":
                case "guest":
                case "authenticate":
                case "authentication":
                case "verification":
                case "challenge":
                case "signup":
                case "password_reset":
                case "account_verification":
                case "two_factor":
                case "totp":
                case "sso":
                    return true;
                default:
                    break;
            }
        }
        return false;
    }

    /** Effective {host, path} of a request, undoing a relay rewrite shape. */
    static String[] effectiveHostPath(Request req) {
        HttpUrl url = req.url();
        String host = url.host().toLowerCase(Locale.ROOT);
        String path = url.encodedPath();
        if (!RELAY_HOST.equalsIgnoreCase(host)) {
            String target = req.header("X-Relay-Target-Host");
            if (target != null && !target.trim().isEmpty()) {
                host = target.trim().toLowerCase(Locale.ROOT);
            }
            return new String[] {host, path};
        }
        String rest = path;
        if (rest.startsWith("/direct/")) rest = rest.substring("/direct".length());
        if (rest.startsWith("/proton/")) rest = rest.substring("/proton".length());
        if (rest.startsWith("/__relay/")) {
            String tail = rest.substring("/__relay/".length());
            int slash = tail.indexOf('/');
            host = (slash >= 0 ? tail.substring(0, slash) : tail).toLowerCase(Locale.ROOT);
            path = slash >= 0 ? tail.substring(slash) : "/";
            return new String[] {host, path};
        }
        // Host-swap form (Bypass withheld): relay host + original path.
        String target = req.header("X-Relay-Target-Host");
        host = target != null && !target.trim().isEmpty()
                ? target.trim().toLowerCase(Locale.ROOT) : "api.x.com";
        return new String[] {host, rest};
    }

    /**
     * Relay must stay off during login: login-flow URLs always go direct
     * (also post-login verification/challenge), and so does any API/web X
     * request made before a user session exists. Media CDN hosts are
     * excluded so post-login media behaviour is unchanged.
     */
    static boolean isLoginOrUnauthenticated(Request req) {
        try {
            String[] hp = effectiveHostPath(req);
            String host = hp[0];
            if (!isXHost(host)) return false;
            if (host.equals("twimg.com") || host.endsWith(".twimg.com")
                    || host.startsWith("video.") || host.startsWith("ton.")) {
                return false;
            }
            if (isLoginUrl(host, hp[1])) return true;
            return !hasUserAuth(req);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * XChat websocket (chat-ws.x.com/ws) cannot upgrade through the HTTP
     * relay worker: the worker answers 426 Upgrade Required, GraphQL reads
     * keep working but sending dies ("Disconnected"). Phone-proven
     * 2026-12-21. Websocket upgrade requests therefore go direct by
     * default (toggle mega_chat_ws_direct, order 801); trade-off: the
     * chat-ws connection egresses from the phone IP instead of the relay,
     * while all GraphQL/API traffic stays relayed.
     */
    static boolean isWebSocketUpgrade(Request req) {
        String upgrade = req.header("Upgrade");
        if (upgrade != null && upgrade.toLowerCase(Locale.ROOT).contains("websocket")) {
            return true;
        }
        String host = req.url().host().toLowerCase(Locale.ROOT);
        return host.equals("chat-ws.x.com") || host.contains("-ws.")
                || host.startsWith("ws.") || host.contains("websocket");
    }

    static boolean isChatWsDirectEnabled() {
        try {
            return app.morphe.extension.crimera.settings.SettingsRegistry
                    .getBooleanOrDefault("newx.advanced.mega_chat_ws_direct", true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Undo a relay rewrite for a websocket request already pointing at the worker. */
    static Request unrelay(Request req) {
        String target = req.header("X-Relay-Target-Host");
        HttpUrl url = req.url();
        if (!RELAY_HOST.equalsIgnoreCase(url.host())) {
            return req.newBuilder()
                    .removeHeader("X-Relay-Target-Host")
                    .removeHeader("X-Relay-Mode")
                    .build();
        }
        String[] hp = effectiveHostPath(req);
        String host = hp[0];
        String realPath = hp[1];
        if (target != null && !target.trim().isEmpty()) host = target.trim();
        HttpUrl.Builder builder = new HttpUrl.Builder()
                .scheme("https").host(host).encodedPath(realPath);
        if (url.encodedQuery() != null) builder.encodedQuery(url.encodedQuery());
        return req.newBuilder().url(builder.build())
                .removeHeader("X-Relay-Target-Host")
                .removeHeader("X-Relay-Mode")
                .build();
    }

    static HttpUrl relayUrl(HttpUrl url) {
        return relayUrl(url, SwissProfile.relayModeHeader());
    }

    static HttpUrl relayUrl(HttpUrl url, String mode) {
        String prefix = "direct".equals(mode) ? "/direct" : "/proton";
        HttpUrl.Builder builder = new HttpUrl.Builder()
                .scheme("https")
                .host(RELAY_HOST)
                .encodedPath(prefix + "/__relay/" + url.host().toLowerCase(Locale.ROOT) + url.encodedPath());
        if (url.encodedQuery() != null) {
            builder.encodedQuery(url.encodedQuery());
        }
        return builder.build();
    }

    private static void normalizeSwissHeaders(Request req, Request.Builder builder) {
        String appTz = req.header("x-app-timezone");
        if (appTz != null && !"Europe/Zurich".equals(appTz)) {
            builder.header("x-app-timezone", "Europe/Zurich");
        }
        String devLang = req.header("X-Device-Accept-Language");
        if (devLang != null) {
            String lower = devLang.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("id") || lower.startsWith("in")) {
                builder.header("X-Device-Accept-Language", "de-CH,de;q=0.9");
            }
        }
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request req = chain.request();
        if (!SwissProfile.isRelayAllHostsEnabled()) {
            return chain.proceed(req);
        }

        HttpUrl url = req.url();
        String host = url.host();
        // Login first: relay inactive during login/auth/onboarding and
        // before a user session exists. Undo any earlier relay rewrite
        // (Bypass withheld) and mark it so the network-layer kill-switch
        // lets it through; the marker is stripped before the wire.
        if (isLoginOrUnauthenticated(req)) {
            Request direct = unrelay(req);
            return chain.proceed(direct.newBuilder()
                    .removeHeader(LOGIN_DIRECT_HEADER)
                    .header(LOGIN_DIRECT_HEADER, "1")
                    .build());
        }
        // XChat websocket must not go through the HTTP relay (426).
        if (isWebSocketUpgrade(req) && isChatWsDirectEnabled()) {
            return chain.proceed(unrelay(req));
        }
        // S split-tunnel: media CDN direct (API/login stay relayed).
        try {
            if (host != null
                    && app.morphe.extension.newx.mega.MegaPrivacy.isMediaHost(host)
                    && app.morphe.extension.crimera.settings.SettingsRegistry
                            .getBooleanOrDefault("newx.advanced.mega_split_tunnel_media_direct", false)) {
                return chain.proceed(req.newBuilder().header("X-Piko-Split-Direct", "1").build());
            }
        } catch (Throwable ignored) { }
        String relayTarget = req.header("X-Relay-Target-Host");
        boolean alreadyRelayed = RELAY_HOST.equalsIgnoreCase(host)
                || (relayTarget != null && !relayTarget.trim().isEmpty());

        String mode = SwissProfile.relayModeHeader();
        Request outgoing = req;
        if (alreadyRelayed) {
            if (!mode.equalsIgnoreCase(req.header("X-Relay-Mode"))) {
                Request.Builder builder = req.newBuilder().header("X-Relay-Mode", mode);
                normalizeSwissHeaders(req, builder);
                outgoing = builder.build();
            }
        } else if (isXHost(host)) {
            Request.Builder builder = req.newBuilder()
                    .url(relayUrl(url, mode))
                    .header("X-Relay-Target-Host", host.toLowerCase(Locale.ROOT))
                    .header("X-Relay-Mode", mode);
            normalizeSwissHeaders(req, builder);
            outgoing = builder.build();
        } else {
            return chain.proceed(req);
        }

        Response response = chain.proceed(outgoing);

        String location = response.header("Location");
        if (location != null) {
            HttpUrl resolved = url.resolve(location);
            if (resolved != null && isXHost(resolved.host())
                    && !resolved.host().toLowerCase(Locale.ROOT).contains("-ws.")
                    && !RELAY_HOST.equalsIgnoreCase(resolved.host())) {
                return response.newBuilder()
                        .header("Location", relayUrl(resolved, mode).toString())
                        .build();
            }
        }
        return response;
    }
}
