package app.morphe.extension.newx.mega;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;
import java.util.TreeMap;

public final class MegaQuotaTest {
    private static final String V720 =
            "https://video.twimg.com/ext_tw_video/123/pu/vid/avc1/720x1280/aaa.mp4?tag=12";
    private static final String V360 =
            "https://video.twimg.com/ext_tw_video/123/pu/vid/avc1/360x640/bbb.mp4?tag=12";
    private static final String V240 =
            "https://video.twimg.com/ext_tw_video/123/pu/vid/avc1/240x426/ccc.mp4?tag=12";

    @Test
    public void variantParsing() {
        assertEquals(720, MegaQuota.variantShortSide(V720));
        assertEquals(360, MegaQuota.variantShortSide(V360));
        assertEquals(0, MegaQuota.variantShortSide("https://video.twimg.com/pl/x.m3u8"));
        assertEquals("123", MegaQuota.videoIdOf(V720));
        assertNull(MegaQuota.videoIdOf("https://example.com/a.mp4"));
    }

    @Test
    public void chooseVariantCapsAndAudioOnly() {
        Map<Integer, String> variants = new TreeMap<>();
        variants.put(720, V720);
        variants.put(360, V360);
        variants.put(240, V240);
        assertEquals(V360, MegaQuota.chooseVariant(variants, 480, false));
        assertEquals(V720, MegaQuota.chooseVariant(variants, 720, false));
        // Everything above the cap: smallest wins instead of nothing.
        assertEquals(V240, MegaQuota.chooseVariant(variants, 144, false));
        assertEquals(V240, MegaQuota.chooseVariant(variants, 0, true));
        assertNull(MegaQuota.chooseVariant(variants, 0, false));
        assertNull(MegaQuota.chooseVariant(null, 360, false));
    }

    @Test
    public void payloadRewriteDowngradesVideoAndImage() {
        String json = "{\"variants\":[{\"url\":\"" + V720 + "\"},{\"url\":\"" + V360
                + "\"},{\"url\":\"" + V240 + "\"}],"
                + "\"img\":\"https://pbs.twimg.com/media/AbC.jpg?format=jpg&name=orig\"}";
        String out = MegaQuota.rewritePayload(json, 360, false, "small");
        assertFalse(out.contains("720x1280"));
        assertTrue(out.contains("360x640"));
        assertTrue(out.contains("name=small"));
        assertFalse(out.contains("name=orig"));
    }

    @Test
    public void payloadRewriteHandlesEscapedSlashes() {
        String json = "{\"a\":\"https:\\/\\/video.twimg.com\\/ext_tw_video\\/123\\/pu\\/vid"
                + "\\/avc1\\/720x1280\\/aaa.mp4\",\"b\":\"https:\\/\\/video.twimg.com"
                + "\\/ext_tw_video\\/123\\/pu\\/vid\\/avc1\\/240x426\\/ccc.mp4\"}";
        String out = MegaQuota.rewritePayload(json, 240, false, "");
        assertFalse(out.contains("720x1280"));
        assertTrue(out.contains("240x426"));
        assertTrue(out.contains("\\/"));
    }

    @Test
    public void payloadRewriteAudioOnlyPicksSmallest() {
        String json = "[\"" + V720 + "\",\"" + V360 + "\",\"" + V240 + "\"]";
        String out = MegaQuota.rewritePayload(json, 0, true, "");
        assertFalse(out.contains("720x1280"));
        assertFalse(out.contains("360x640"));
        assertTrue(out.contains("240x426"));
    }

    @Test
    public void imageDowngradeForms() {
        assertEquals("https://pbs.twimg.com/media/AbC.jpg?format=jpg&name=medium",
                MegaQuota.downgradeImageUrl(
                        "https://pbs.twimg.com/media/AbC.jpg?format=jpg&name=4096x4096",
                        "medium"));
        assertEquals("https://pbs.twimg.com/media/AbC.jpg:small",
                MegaQuota.downgradeImageUrl("https://pbs.twimg.com/media/AbC.jpg:orig", "small"));
        // Already below the cap: untouched.
        assertEquals("https://pbs.twimg.com/media/AbC.jpg?format=jpg&name=small",
                MegaQuota.downgradeImageUrl(
                        "https://pbs.twimg.com/media/AbC.jpg?format=jpg&name=small", "large"));
    }

    @Test
    public void hlsMasterFilteredToCap() {
        String playlist = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\n720.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n360.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=426x240\n240.m3u8\n";
        String capped = MegaQuota.filterHlsPlaylist(playlist, 360, false);
        assertFalse(capped.contains("720.m3u8"));
        assertTrue(capped.contains("360.m3u8"));
        assertTrue(capped.contains("240.m3u8"));
        String audioOnly = MegaQuota.filterHlsPlaylist(playlist, 0, true);
        assertFalse(audioOnly.contains("360.m3u8"));
        assertTrue(audioOnly.contains("240.m3u8"));
        // Segment playlist passes through.
        String segments = "#EXTM3U\n#EXTINF:6.0,\nseg1.ts\n";
        assertEquals(segments, MegaQuota.filterHlsPlaylist(segments, 240, false));
    }

    @Test
    public void telemetryBlockList() {
        assertTrue(MegaQuota.isBlockedTelemetry("ads-twitter.com", "/"));
        assertTrue(MegaQuota.isBlockedTelemetry("analytics.twitter.com", "/"));
        assertTrue(MegaQuota.isBlockedTelemetry("x.com", "/i/api/1.1/jot/client_event.json"));
        assertFalse(MegaQuota.isBlockedTelemetry("x.com", "/i/api/graphql/HomeTimeline"));
        assertFalse(MegaQuota.isBlockedTelemetry("video.twimg.com", "/ext_tw_video/1/x.mp4"));
    }
}
