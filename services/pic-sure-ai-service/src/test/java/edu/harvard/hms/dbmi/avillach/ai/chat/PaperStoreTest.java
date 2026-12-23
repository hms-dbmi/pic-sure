package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A paper lives exactly as long as its conversation: the store has no timer of its own and follows the conversation store. */
class PaperStoreTest {

    private static final ConversationStore.Key ONE = new ConversationStore.Key("owner-a", "c1");
    private static final ConversationStore.Key TWO = new ConversationStore.Key("owner-a", "c2");
    private static final ConversationStore.Key THREE = new ConversationStore.Key("owner-a", "c3");

    private final AtomicLong nanos = new AtomicLong();
    private final InMemoryConversationStore conversations =
        new InMemoryConversationStore(Duration.ofMinutes(60), 50, 1_000_000, 2, 1000, nanos::get);
    private final PaperStore papers = new PaperStore(conversations);

    private static Paper paper(String id) {
        return new Paper(id, new PaperText(List.of("text of " + id)));
    }

    private void attach(ConversationStore.Key key, String id) {
        conversations.open(key);
        assertTrue(papers.putIfAbsent(key, paper(id)));
    }

    @Test
    void oneConversationNeverSeesAnothers() {
        attach(ONE, "p1");

        assertEquals("p1", papers.find(ONE).orElseThrow().id());
        assertEquals(Optional.empty(), papers.find(TWO));
    }

    @Test
    void oneOwnerNeverSeesAnothers() {
        attach(ONE, "p1");

        assertEquals(Optional.empty(), papers.find(new ConversationStore.Key("owner-b", "c1")));
    }

    @Test
    void aSecondPaperIsRefusedAndTheFirstIsKept() {
        attach(ONE, "p1");

        assertFalse(papers.putIfAbsent(ONE, paper("p2")));

        assertEquals("p1", papers.find(ONE).orElseThrow().id());
    }

    @Test
    void aPaperIsDroppedWithItsConversation() {
        attach(ONE, "p1");
        attach(TWO, "p2");

        conversations.open(THREE); // past the owner's limit of two
        assertEquals(Optional.empty(), papers.find(ONE));
        assertTrue(papers.find(TWO).isPresent());

        nanos.addAndGet(Duration.ofMinutes(61).toNanos());
        conversations.turns(new ConversationStore.Key("owner-b", "other"));
        assertEquals(Optional.empty(), papers.find(TWO), "idled out");
    }

    @Test
    void aPaperOutlivesAnotherConversationsExpiry() {
        conversations.append(ONE, new ConversationTurn("hello", "reply", List.of(), null));
        nanos.addAndGet(Duration.ofMinutes(61).toNanos());

        attach(TWO, "p2"); // the call that notices the first one's expiry
        conversations.append(TWO, new ConversationTurn("reproduce it", "reply", List.of(), null));

        assertTrue(papers.find(TWO).isPresent());
    }

    @Test
    void aNewPaperSurvivesTheExpiryOfTheSameConversationsOldOne() {
        attach(ONE, "old");
        nanos.addAndGet(Duration.ofMinutes(61).toNanos());

        attach(ONE, "new");
        conversations.append(ONE, new ConversationTurn("hello", "reply", List.of(), null));

        assertEquals("new", papers.find(ONE).orElseThrow().id());
    }

    private static Paper paper(String id, int pdfBytes) {
        return new Paper(id, new PaperText(List.of("text of " + id)), new byte[pdfBytes]);
    }

    @Test
    void pastTheTotalTheOldestPdfGoesAndItsTextStays() {
        PaperStore small = new PaperStore(conversations, 100);
        small.putIfAbsent(ONE, paper("p1", 60));
        small.putIfAbsent(TWO, paper("p2", 40));
        assertEquals(60, small.find(ONE).orElseThrow().pdf().length, "exactly at the limit");

        small.putIfAbsent(THREE, paper("p3", 1));

        assertNull(small.find(ONE).orElseThrow().pdf());
        assertEquals(List.of("text of p1"), small.find(ONE).orElseThrow().text().pages());
        assertEquals(40, small.find(TWO).orElseThrow().pdf().length);
        assertEquals(1, small.find(THREE).orElseThrow().pdf().length);
    }

    @Test
    void aDroppedPaperNoLongerCountsTowardsTheTotal() {
        PaperStore small = new PaperStore(conversations, 100);
        small.putIfAbsent(ONE, paper("p1", 60));
        small.dropOwner("owner-a");
        ConversationStore.Key other = new ConversationStore.Key("owner-b", "c1");
        small.putIfAbsent(other, paper("p2", 60));

        small.putIfAbsent(new ConversationStore.Key("owner-b", "c2"), paper("p3", 40));

        assertEquals(60, small.find(other).orElseThrow().pdf().length);
    }

    @Test
    void droppingAnOwnerLeavesTheOthersPapers() {
        ConversationStore.Key other = new ConversationStore.Key("owner-b", "c1");
        attach(ONE, "p1");
        attach(TWO, "p2");
        attach(other, "p3");

        papers.dropOwner("owner-a");

        assertEquals(Optional.empty(), papers.find(ONE));
        assertEquals(Optional.empty(), papers.find(TWO));
        assertTrue(papers.find(other).isPresent());
    }
}
