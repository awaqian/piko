package app.morphe.extension.newx.swissprofile;

import java.io.IOException;
import java.util.Locale;

import app.morphe.extension.newx.mega.MegaPrivacy;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * OkHttp network interceptor installed on every OkHttpClient built by X when "Swiss profile" is enabled.
 * <ul>
 *   <li>When the Bypass withheld relay rewrites api.x.com requests to x-relay-ch and the user enables
 *       the Piko setting "Swiss Proton VPN relay", injects {@code X-Relay-Mode: proton} so the Worker
 *       streams the request through the Proton Switzerland tunnel.</li>
 *   <li>Normalizes {@code x-app-timezone} and {@code X-Device-Accept-Language} headers so Indonesian
 *       device signals are never sent on the wire.</li>
 * </ul>
 */
public final class SwissNetworkInterceptor implements Interceptor {
    public static final SwissNetworkInterceptor INSTANCE = new SwissNetworkInterceptor();

    private SwissNetworkInterceptor() {
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request req = chain.request();
        HttpUrl url = req.url();
        String host = url != null ? url.host() : null;
        String relayTarget = req.header("X-Relay-Target-Host");
        boolean isRelayed = relayTarget != null && !relayTarget.trim().isEmpty();
        boolean isXHost = SwissRelayAllHostsInterceptor.isXHost(host);

        if (!isRelayed && !isXHost) {
            return chain.proceed(req);
        }

        // Real network-layer kill-switch (runs AFTER SwissRelayAllHostsInterceptor):
        // if an X host still reaches the wire unrelayed (and is not explicitly
        // marked split-tunnel direct), block it with 503 and log the leak.
        boolean loginDirect =
                req.header(SwissRelayAllHostsInterceptor.LOGIN_DIRECT_HEADER) != null;
        if (isXHost && !isRelayed && !MegaPrivacy.isRelayHost(host) && !loginDirect
                && req.header(MegaPrivacy.SPLIT_DIRECT_HEADER) == null) {
            boolean killOn = false;
            try {
                killOn = MegaPrivacy.isRelayKillSwitchEnabled();
            } catch (Throwable ignored) { }
            if (killOn) {
                MegaPrivacy.recordLeak("killswitch-network-direct-x-host", host);
                return new Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body(ResponseBody.create(
                                "{\"error\":\"piko relay kill-switch: direct X host blocked at network layer\"}",
                                MediaType.get("application/json")))
                        .build();
            }
            MegaPrivacy.recordLeak("network-direct-x-host", host);
        }

        Request.Builder builder = null;

        // Login-direct marker is internal only: never send it to X.
        if (loginDirect) {
            builder = req.newBuilder()
                    .removeHeader(SwissRelayAllHostsInterceptor.LOGIN_DIRECT_HEADER)
                    .removeHeader("X-Relay-Mode")
                    .removeHeader("X-Relay-Target-Host");
        }

        if (isRelayed && SwissProfile.isRelayAllHostsEnabled()) {
            // Selected egress mode: proton = Worker + Proton Swiss,
            // direct = Worker murni (Cloudflare egress only).
            if (builder == null) builder = req.newBuilder();
            builder.header("X-Relay-Mode", SwissProfile.relayModeHeader());
        } else if (isRelayed && SwissProfile.isProtonRelayEnabled()) {
            if (builder == null) builder = req.newBuilder();
            builder.header("X-Relay-Mode", "proton");
        }

        String appTz = req.header("x-app-timezone");
        if (appTz != null && !"Europe/Zurich".equals(appTz)) {
            if (builder == null) builder = req.newBuilder();
            builder.header("x-app-timezone", "Europe/Zurich");
        }

        String devLang = req.header("X-Device-Accept-Language");
        if (devLang != null) {
            String lower = devLang.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("id") || lower.startsWith("in")) {
                if (builder == null) builder = req.newBuilder();
                builder.header("X-Device-Accept-Language", "de-CH,de;q=0.9");
            }
        }

        return chain.proceed(builder != null ? builder.build() : req);
    }
}
