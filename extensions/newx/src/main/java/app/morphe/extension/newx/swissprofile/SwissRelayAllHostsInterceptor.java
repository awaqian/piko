package app.morphe.extension.newx.swissprofile;

import java.io.IOException;
import java.util.Locale;

import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * OkHttp APPLICATION interceptor (URL rewrite must happen before the network
 * layer) that sends every X host -- login onboarding on jf.x.com included --
 * through the Swiss relay instead of only the API hosts the Bypass withheld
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
 * <p>Not covered: WebView traffic and Google/passkey hosts, which do not go
 * through OkHttp.
 */
public final class SwissRelayAllHostsInterceptor implements Interceptor {
    public static final SwissRelayAllHostsInterceptor INSTANCE = new SwissRelayAllHostsInterceptor();

    static final String RELAY_HOST = "x-relay-ch.goldss1.workers.dev";

    private SwissRelayAllHostsInterceptor() {
    }

    static boolean isXHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("x.com") || h.endsWith(".x.com")
                || h.equals("twitter.com") || h.endsWith(".twitter.com")
                || h.equals("twimg.com") || h.endsWith(".twimg.com");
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
                    && !RELAY_HOST.equalsIgnoreCase(resolved.host())) {
                return response.newBuilder()
                        .header("Location", relayUrl(resolved, mode).toString())
                        .build();
            }
        }
        return response;
    }
}
