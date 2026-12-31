package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

class CellLogStoreTest {

    /** A conversation store that holds nothing and lets the test fire the owner-dropped hook. */
    private static final class FakeConversations implements ConversationStore {
        Consumer<String> listener;

        @Override
        public List<ConversationTurn> turns(Key key) {
            return List.of();
        }

        @Override
        public void append(Key key, ConversationTurn turn) {}

        @Override
        public void onOwnerDropped(Consumer<String> listener) {
            this.listener = listener;
        }
    }

    private static final ConversationStore.Key A1 = new ConversationStore.Key("owner-a", "conv-1");
    private static final ConversationStore.Key A2 = new ConversationStore.Key("owner-a", "conv-2");
    private static final ConversationStore.Key B1 = new ConversationStore.Key("owner-b", "conv-1");

    @Test
    void forKeyReturnsTheSameLogEachTime() {
        CellLogStore store = new CellLogStore(new FakeConversations(), Duration.ofHours(1), 100);

        assertSame(store.forKey(A1), store.forKey(A1));
        assertNotSame(store.forKey(A1), store.forKey(A2));
    }

    @Test
    void existingDoesNotCreate() {
        CellLogStore store = new CellLogStore(new FakeConversations(), Duration.ofHours(1), 100);

        assertEquals(Optional.empty(), store.existing(A1));
        store.forKey(A1);
        assertEquals(true, store.existing(A1).isPresent());
    }

    @Test
    void anotherOwnersLogIsNeverReturned() {
        CellLogStore store = new CellLogStore(new FakeConversations(), Duration.ofHours(1), 100);

        store.forKey(A1);

        assertEquals(Optional.empty(), store.existing(B1));
    }

    @Test
    void ownerDropClearsOnlyThatOwner() {
        FakeConversations conversations = new FakeConversations();
        CellLogStore store = new CellLogStore(conversations, Duration.ofHours(1), 100);
        store.forKey(A1);
        store.forKey(A2);
        store.forKey(B1);

        conversations.listener.accept("owner-a");

        assertEquals(Optional.empty(), store.existing(A1));
        assertEquals(Optional.empty(), store.existing(A2));
        assertEquals(true, store.existing(B1).isPresent());
    }
}
