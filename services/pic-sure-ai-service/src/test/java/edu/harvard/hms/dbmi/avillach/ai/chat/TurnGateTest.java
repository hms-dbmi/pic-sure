package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.github.benmanes.caffeine.cache.Ticker;

import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The two chat endpoints share one reply store, so a reply stored by one must never be replayed or fetched by the other. */
class TurnGateTest {

    private static final ChatRequest REQUEST = new ChatRequest("hi", "conv-1", "req-1", null, null, null);
    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");

    private final InMemoryTurnResultStore results =
        new InMemoryTurnResultStore(Duration.ofMinutes(10), Duration.ofMinutes(5), 10, 10, Ticker.systemTicker());
    private final TurnGate chat = new TurnGate(results, "/chat");
    private final TurnGate workbench = new TurnGate(results, "/workbench/chat");

    @Test
    void theSameRequestIdOnTheOtherEndpointRunsItsOwnTurnAndIsNeverReplayed() {
        AtomicInteger turns = new AtomicInteger();

        chat.run(REQUEST, CALLER, (request, caller) -> {
            turns.incrementAndGet();
            return ChatResponse.textOnly("plain");
        });
        ChatResponse viaWorkbench = workbench.run(REQUEST, CALLER, (request, caller) -> {
            turns.incrementAndGet();
            return ChatResponse.textOnly("workbench");
        });

        assertEquals("workbench", viaWorkbench.response());
        assertEquals(2, turns.get());
    }

    @Test
    void aReplyIsNotFetchableThroughTheOtherEndpoint() {
        workbench.run(REQUEST, CALLER, (request, caller) -> ChatResponse.textOnly("workbench"));

        assertEquals(HttpStatus.OK, workbench.result("req-1", CALLER).getStatusCode());
        PicsureException missing = assertThrows(PicsureException.class, () -> chat.result("req-1", CALLER));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatus());
    }

    @Test
    void theSameMessageRunningOnTheOtherEndpointIsStillADuplicate() {
        ChatRequest other = new ChatRequest("hi", "conv-1", "req-2", null, null, null);

        PicsureException refused = assertThrows(
            PicsureException.class, () -> chat.run(REQUEST, CALLER, (request, caller) -> workbench.run(other, CALLER, (r, c) -> {
                throw new AssertionError("a duplicate must not run a turn");
            }))
        );

        assertEquals(HttpStatus.CONFLICT, refused.getStatus());
        assertTrue(refused.getMessage().contains("other chat endpoint"), refused.getMessage());
    }
}
