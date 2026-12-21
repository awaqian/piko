package app.morphe.extension.newx.mega;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public final class MegaHideMetricsTest {
    @Test
    public void stripsCountsAndRemovesViewCount() {
        Entry reply = new Entry(Action.Reply, 12L, true);
        Entry favorite = new Entry(Action.Favorite, 3400L, false);
        Entry viewCount = new Entry(Action.ViewCount, 99999L, true);
        Entry share = new Entry(Action.TwitterShare, null, true);
        List<Object> actions = new ArrayList<>(List.of(reply, favorite, viewCount, share));

        List<?> result = MegaLocal.stripInlineMetrics(actions, true);

        assertEquals(3, result.size());
        Entry strippedReply = (Entry) result.get(0);
        assertEquals(Action.Reply, strippedReply.actionType);
        assertNull(strippedReply.count);
        assertTrue(strippedReply.isEnabled);
        Entry strippedFavorite = (Entry) result.get(1);
        assertEquals(Action.Favorite, strippedFavorite.actionType);
        assertNull(strippedFavorite.count);
        assertFalse(strippedFavorite.isEnabled);
        // Already count-less entries keep their identity.
        assertSame(share, result.get(2));
        // Originals are not mutated.
        assertEquals(Long.valueOf(12L), reply.count);
        assertEquals(4, actions.size());
    }

    @Test
    public void disabledReturnsOriginalList() {
        List<Object> actions = new ArrayList<>(
                List.of(new Entry(Action.Favorite, 5L, true), new Entry(Action.ViewCount, 6L, true)));

        assertSame(actions, MegaLocal.stripInlineMetrics(actions, false));
    }

    @Test
    public void unknownEntryShapesAreKept() {
        Object unknown = new Object();
        List<Object> actions = new ArrayList<>(List.of(unknown, "Reply"));

        List<?> result = MegaLocal.stripInlineMetrics(actions, true);

        assertSame(actions, result);
    }

    @Test
    public void copyTextHandlerLabelsOnlyItsCarrier() {
        assertEquals("Copy post text",
                MegaCopyTextHandler.labelFor(Carrier.FosnrAppealWarning, "native"));
        assertEquals("native", MegaCopyTextHandler.labelFor(Carrier.Native, "native"));
        assertTrue(MegaCopyTextHandler.usesIcon(Carrier.FosnrAppealWarning));
        assertFalse(MegaCopyTextHandler.usesIcon(Carrier.Native));
        assertFalse(MegaCopyTextHandler.handleOptionAction(null, Carrier.Native));
    }

    private enum Action {
        Reply,
        Favorite,
        ViewCount,
        TwitterShare,
    }

    private enum Carrier {
        Native,
        FosnrAppealWarning,
    }

    /** Mirrors X's InlineActionEntry(actionType, count, isEnabled) shape. */
    private static final class Entry {
        final Action actionType;
        final Long count;
        final boolean isEnabled;

        Entry(Action actionType, Long count, boolean isEnabled) {
            this.actionType = actionType;
            this.count = count;
            this.isEnabled = isEnabled;
        }
    }
}
