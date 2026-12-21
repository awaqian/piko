package app.morphe.extension.newx.swissprofile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import okhttp3.Request;

public final class SwissRelayWebSocketTest {
    @Test
    public void detectsChatWsUpgrade() {
        Request ws = new Request.Builder()
                .url("https://chat-ws.x.com/ws?x=1")
                .header("Upgrade", "websocket")
                .build();
        assertTrue(SwissRelayAllHostsInterceptor.isWebSocketUpgrade(ws));

        Request api = new Request.Builder()
                .url("https://api.x.com/graphql/abc/HomeTimeline")
                .build();
        assertFalse(SwissRelayAllHostsInterceptor.isWebSocketUpgrade(api));
    }

    @Test
    public void unrelaysWorkerUrl() {
        Request relayed = new Request.Builder()
                .url("https://x-relay-ch.goldss1.workers.dev/proton/__relay/chat-ws.x.com/ws?x=1")
                .header("Upgrade", "websocket")
                .header("X-Relay-Target-Host", "chat-ws.x.com")
                .header("X-Relay-Mode", "proton")
                .build();
        Request direct = SwissRelayAllHostsInterceptor.unrelay(relayed);
        assertEquals("chat-ws.x.com", direct.url().host());
        assertEquals("/ws", direct.url().encodedPath());
        assertEquals("x=1", direct.url().encodedQuery());
        assertEquals(null, direct.header("X-Relay-Mode"));
    }
}
