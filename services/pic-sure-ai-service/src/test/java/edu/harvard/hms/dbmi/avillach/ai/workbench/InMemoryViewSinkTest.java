package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void oneLargeViewCanDropSeveralOldOnes() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 100);
        String a = sink.put("alice", "s", of(30));
        String b = sink.put("alice", "s", of(30));
        String c = sink.put("alice", "s", of(30));
        String big = sink.put("alice", "s", of(90));

        assertThat(sink.get("alice", a)).isEmpty();
        assertThat(sink.get("alice", b)).isEmpty();
        assertThat(sink.get("alice", c)).isEmpty();
        assertThat(sink.get("alice", big)).isPresent();
        assertThat(sink.count("alice")).isEqualTo(1);
    }

    @Test
    void exactlyTheBudgetIsKeptAndOneOverDropsTheOldest() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 100);
        String a = sink.put("alice", "s", of(50));
        String b = sink.put("alice", "s", of(50));
        assertThat(sink.get("alice", a)).as("100 of 100 fits").isPresent();

        String c = sink.put("alice", "s", of(1));

        assertThat(sink.get("alice", a)).isEmpty();
        assertThat(sink.get("alice", b)).isPresent();
        assertThat(sink.get("alice", c)).isPresent();
    }

    @Test
    void theCountLimitDropsTheOldestWhateverTheirSize() {
        InMemoryViewSink sink = new InMemoryViewSink(2, 1_000_000);
        String a = sink.put("alice", "s", of(1));
        String b = sink.put("alice", "s", of(1));
        String c = sink.put("alice", "s", of(1));

        assertThat(sink.get("alice", a)).isEmpty();
        assertThat(sink.get("alice", b)).isPresent();
        assertThat(sink.get("alice", c)).isPresent();
    }

    @Test
    void droppingASessionRemovesOnlyItsViewsAndFreesTheirBudget() {
        InMemoryViewSink sink = new InMemoryViewSink(10, 100);
        String gone = sink.put("alice", "s1", of(60));
        String other = sink.put("alice", "s2", of(30));
        String bobs = sink.put("bob", "s1", of(60));

        sink.dropAll("alice", "s1");

        assertThat(sink.get("alice", gone)).isEmpty();
        assertThat(sink.get("alice", other)).isPresent();
        assertThat(sink.get("bob", bobs)).as("another owner's session of the same id").isPresent();
        // The dropped 60 no longer counts: 30 + 60 fits in 100 without evicting anything.
        String next = sink.put("alice", "s2", of(60));
        assertThat(sink.get("alice", other)).isPresent();
        assertThat(sink.get("alice", next)).isPresent();
        sink.dropAll("alice", "s2");
        assertThat(sink.count("alice")).isZero();
        sink.dropAll("alice", "never-existed");
    }

    @Test
    void aSinkWithNoRoomForAViewIsRefusedAtStartupWithTheSettingNamed() {
        assertThatThrownBy(() -> new InMemoryViewSink(0, 100)).hasMessageContaining("views-per-owner");
        assertThatThrownBy(() -> new InMemoryViewSink(5, 0)).hasMessageContaining("bytes-per-owner");
    }
}
