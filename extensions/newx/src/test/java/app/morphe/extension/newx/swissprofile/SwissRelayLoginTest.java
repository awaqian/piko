package app.morphe.extension.newx.swissprofile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import okhttp3.Request;

public final class SwissRelayLoginTest {
    private static Request.Builder req(String url) {
        return new Request.Builder().url(url);
    }

    @Test
    public void onboardingAndGuestGoDirect() {
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://jf.x.com/i/jf/onboarding/web/task.json").build()));
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://api.x.com/1.1/guest/activate.json")
                        .header("Authorization", "Bearer app-token").build()));
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://api.x.com/1.1/onboarding/task.json")
                        .header("Authorization", "Bearer app-token")
                        .header("x-guest-token", "guest123").build()));
    }

    @Test
    public void bearerOnlyApiIsUnauthenticated() {
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://api.x.com/graphql/abc/HomeTimeline")
                        .header("Authorization", "Bearer app-token").build()));
    }

    @Test
    public void loggedInApiIsRelayed() {
        assertFalse(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://api.x.com/graphql/abc/HomeTimeline")
                        .header("Authorization", "Bearer app-token")
                        .header("Cookie", "ct0=csrf; auth_token=session123")
                        .header("x-csrf-token", "csrf").build()));
        assertFalse(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://api.x.com/1.1/statuses/home_timeline.json")
                        .header("Authorization",
                                "OAuth oauth_token=\"tok\", oauth_signature=\"sig\"")
                        .build()));
    }

    @Test
    public void loginPathStaysDirectEvenWithSession() {
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://x.com/i/flow/login")
                        .header("Cookie", "auth_token=session123").build()));
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://api.x.com/1.1/account/verification.json")
                        .header("Cookie", "auth_token=session123").build()));
    }

    @Test
    public void mediaUnauthenticatedUnchanged() {
        assertFalse(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://pbs.twimg.com/media/abc.jpg").build()));
        assertFalse(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(
                req("https://video.twimg.com/ext_tw_video/1/vid/720x720/a.mp4")
                        .build()));
    }

    @Test
    public void unrelaysHostSwapForm() {
        Request relayed = req(
                        "https://x-relay-ch.goldss1.workers.dev/1.1/onboarding/task.json?x=1")
                .header("X-Relay-Target-Host", "api.x.com")
                .header("X-Relay-Mode", "direct")
                .build();
        assertTrue(SwissRelayAllHostsInterceptor.isLoginOrUnauthenticated(relayed));
        Request direct = SwissRelayAllHostsInterceptor.unrelay(relayed);
        assertEquals("api.x.com", direct.url().host());
        assertEquals("/1.1/onboarding/task.json", direct.url().encodedPath());
        assertEquals(null, direct.header("X-Relay-Mode"));
    }
}
