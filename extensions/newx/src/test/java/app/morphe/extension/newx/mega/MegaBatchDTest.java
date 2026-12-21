package app.morphe.extension.newx.mega;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;
import java.util.Map;

public final class MegaBatchDTest {

    @Test
    public void snowflakeTimeFromId() {
        // (1700000000000 - 1288834974657) << 22
        long id = (1700000000000L - 1288834974657L) << 22;
        assertEquals(1700000000000L, MegaBatchD.snowflakeMillis(String.valueOf(id)));
        assertEquals(0L, MegaBatchD.snowflakeMillis("not-a-number"));
        assertEquals(0L, MegaBatchD.snowflakeMillis("-5"));
    }

    @Test
    public void mediaUrlsOnlyFromUrlLabelsOnTwimgHosts() {
        String model = "CanonicalPost(id=1, media=[Photo(url=https://pbs.twimg.com/media/abc.jpg), "
                + "Video(url=https://video.twimg.com/ext_tw_video/1/vid/720x720/x.mp4)], "
                + "avatar=https://pbs.twimg.com/profile_images/a.jpg, "
                + "link=url=https://example.com/not-media.jpg, "
                + "dup=url=https://pbs.twimg.com/media/abc.jpg)";
        assertEquals(
                List.of("https://pbs.twimg.com/media/abc.jpg",
                        "https://video.twimg.com/ext_tw_video/1/vid/720x720/x.mp4"),
                MegaBatchD.extractMediaUrls(model));
        assertTrue(MegaBatchD.extractMediaUrls(null).isEmpty());
        assertTrue(MegaBatchD.extractMediaUrls("no labels here").isEmpty());
    }

    @Test
    public void webhookUrlMustBeHttpsWithoutUserinfo() {
        assertTrue(MegaBatchD.isHttpsWebhookUrl("https://hooks.example.com/piko"));
        assertFalse(MegaBatchD.isHttpsWebhookUrl("http://hooks.example.com/piko"));
        assertFalse(MegaBatchD.isHttpsWebhookUrl("https://user:pass@hooks.example.com/"));
        assertFalse(MegaBatchD.isHttpsWebhookUrl("not a url"));
        assertFalse(MegaBatchD.isHttpsWebhookUrl(""));
        assertFalse(MegaBatchD.isHttpsWebhookUrl(null));
    }

    @Test
    public void normalizeAccountStripsAtAndCase() {
        assertEquals("someuser", MegaBatchD.normalizeAccount(" @SomeUser "));
        assertEquals("", MegaBatchD.normalizeAccount(" @ "));
        assertEquals("", MegaBatchD.normalizeAccount(null));
    }

    private static MegaBatchD.PostRecord post(String id, String author, String text) {
        MegaBatchD.PostRecord record = new MegaBatchD.PostRecord(id);
        record.author = author;
        record.text = text;
        record.postedAtMillis = MegaBatchD.snowflakeMillis(id);
        return record;
    }

    @Test
    public void searchMatchesTextAuthorAndId() {
        List<MegaBatchD.PostRecord> posts = List.of(
                post("100", "alice", "hello world from the timeline"),
                post("200", "bob", "another cached post entirely"));
        assertEquals(1, MegaBatchD.searchPosts(posts, "HELLO").size());
        assertEquals(1, MegaBatchD.searchPosts(posts, "bob").size());
        assertEquals(1, MegaBatchD.searchPosts(posts, "200").size());
        assertEquals(0, MegaBatchD.searchPosts(posts, "missing").size());
        assertEquals(0, MegaBatchD.searchPosts(posts, " ").size());
    }

    @Test
    public void wordDiffShowsAddedAndRemoved() {
        String diff = MegaBatchD.wordDiff("the quick brown fox", "the quick red fox jumps");
        assertTrue(diff.contains("- brown"));
        assertTrue(diff.contains("+ red"));
        assertTrue(diff.contains("+ jumps"));
        assertEquals("(no text change)", MegaBatchD.wordDiff("same text", "same text"));
    }

    @Test
    public void extractiveSummaryPicksSentencesWithAttribution() {
        List<MegaBatchD.PostRecord> posts = List.of(
                post("100", "alice", "Cats sleep all day in the warm sun. Dogs bark at night."),
                post("200", "bob", "Cats and dogs both love warm sunny spots in the house."));
        List<String> summary = MegaBatchD.extractiveSummary(posts, 2);
        assertFalse(summary.isEmpty());
        assertTrue(summary.size() <= 2);
        assertTrue(summary.get(0).contains("(@"));
    }

    @Test
    public void snapshotDiffCountsAddedRemovedChanged() {
        String diff = MegaBatchD.snapshotDiff(
                Map.of("1", "a", "2", "b", "3", "c"),
                Map.of("1", "a", "2", "edited", "4", "d"));
        assertTrue(diff.contains("Added: 1"));
        assertTrue(diff.contains("Removed: 1"));
        assertTrue(diff.contains("Text changed: 1"));
    }

    @Test
    public void csvAndRssLabelSourceHonestly() {
        MegaBatchD.PostRecord record = post("123", "alice", "text, with \"quotes\"");
        record.source = "bookmark-folder";
        String csv = MegaBatchD.toCsv(List.of(record));
        assertTrue(csv.contains("\"bookmark-folder\""));
        assertTrue(csv.contains("\"text, with \"\"quotes\"\"\""));
        String rss = MegaBatchD.toRss(List.of(record), "cache");
        assertTrue(rss.contains("bookmark-folder:123"));
        assertTrue(rss.contains("likes cannot be distinguished"));
    }
}
