package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryViewSinkTest {

    private static UiView of(int chars) {
        return new UiView(List.of(new SandboxMessage.Stream("stdout", "x".repeat(chars))));
    }

    @Test
    void atTheMemoryBudgetTheOldestViewsAreDroppedAndTheirFetchFindsNothing() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 100);
        String first = sink.put("alice", "s", of(60));
        String second = sink.put("alice", "s", of(60));

        assertThat(sink.get("alice", first)).isEmpty();
        assertThat(sink.get("alice", second)).isPresent();
    }

    @Test
    void theNewestViewIsKeptEvenWhenItAloneIsOverTheBudget() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 100);
        String big = sink.put("alice", "s", of(500));

        assertThat(sink.get("alice", big)).isPresent();
    }

    @Test
    void aViewBelongsToItsOwnerOnly() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 1000);
        String ref = sink.put("alice", "s", of(1));

        assertThat(sink.get("bob", ref)).isEmpty();
    }

    @Test
    void theBudgetIsPerOwner() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 100);
        String alice = sink.put("alice", "s", of(90));
        sink.put("bob", "s", of(90));

        assertThat(sink.get("alice", alice)).isPresent();
    }
}
