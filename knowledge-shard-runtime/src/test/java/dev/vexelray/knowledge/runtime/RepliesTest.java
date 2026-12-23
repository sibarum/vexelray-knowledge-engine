package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.runtime.link.Peer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which requests {@link Replies} lets through, and how much it keeps. What it sends is {@code SessionTest}'s. */
final class RepliesTest {

    final Replies replies = new Replies(null);          // the client is away, so nothing is sent

    @Test
    void aRequestIsDoneOnceUntilItsReplyIsHadAndNeverAfter() {
        replies.keep();
        for (long id = 1; id <= 5; id++) {
            assertTrue(replies.fresh(id));
        }
        assertFalse(replies.fresh(3), "still being worked on");
        for (long id = 1; id <= 5; id++) {
            replies.send(null, id, new Done(id));
        }
        assertFalse(replies.fresh(3), "answered");
        replies.received(3, List.of(5L));
        assertEquals(2, replies.kept());
        assertFalse(replies.fresh(1));
        assertFalse(replies.fresh(5));
        replies.received(2, List.of());
        assertFalse(replies.fresh(2), "a late word takes nothing back");
        replies.received(6, List.of());
        assertEquals(0, replies.kept());
        assertTrue(replies.fresh(6));
    }

    @Test
    void aClientThatNeverSaysWhatItHadLosesItsSessionNotTheServersMemory() {
        replies.keep();
        for (long id = 1; id <= Replies.MOST; id++) {
            assertTrue(replies.fresh(id));
            replies.send(null, id, new Done(id));
        }
        assertTrue(replies.keeps());
        replies.fresh(Replies.MOST + 1);
        replies.send(null, Replies.MOST + 1, new Done(Replies.MOST + 1));
        assertFalse(replies.keeps());
        assertEquals(0, replies.kept());
        assertTrue(replies.fresh(7), "it goes by its link alone, where nothing comes twice");
    }
}
