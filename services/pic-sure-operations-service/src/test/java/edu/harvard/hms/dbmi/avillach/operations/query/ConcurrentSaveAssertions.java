package edu.harvard.hms.dbmi.avillach.operations.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import edu.harvard.dbmi.avillach.domain.PicSureStatus;
import edu.harvard.dbmi.avillach.domain.SaveQueryRequest;
import edu.harvard.dbmi.avillach.domain.StoredQuery;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;

/** What must hold after two writers raced on one query row. The H2 and the MySQL tests check the same outcomes through these. */
final class ConcurrentSaveAssertions {

    private ConcurrentSaveAssertions() {}

    /**
     * Checks that of two first saves under different owners one was stored and the other refused with 409, and that the row and its only
     * run are the winner's. A save that failed any other way, such as a lookup that threw before the race began, fails the check with its
     * own stack trace. The row and its runs are read only after the outcomes pass, so a race that stored nothing reports why instead of
     * failing on the missing row.
     *
     * @param picsureId the id both saves stored under
     * @param requests the two requests, in the order their outcomes are listed
     * @param outcomes how each save ended
     * @param stored reads the row after the race
     * @param runs reads the runs of the row after the race, oldest first
     */
    static void assertOneOwnerWon(
        UUID picsureId, List<SaveQueryRequest> requests, List<SaveOutcome> outcomes, Supplier<StoredQuery> stored,
        Supplier<List<QueryRun>> runs
    ) {
        assertThat(outcomes).allSatisfy(outcome -> {
            if (outcome.failure() != null) {
                assertThat(outcome.failure()).isInstanceOf(PicsureException.class);
            }
        });
        assertThat(outcomes).filteredOn(outcome -> outcome.failure() == null).hasSize(1);
        int winner = outcomes.get(0).failure() == null ? 0 : 1;
        assertThat(outcomes.get(winner).saved()).isEqualTo(picsureId);
        assertThat(outcomes.get(1 - winner).failure()).isInstanceOfSatisfying(PicsureException.class, refusal -> {
            assertThat(refusal.getStatus().value()).isEqualTo(409);
            assertThat(refusal.getErrorType()).isEqualTo("conflict");
            assertThat(refusal).hasMessage("Query " + picsureId + " belongs to a different owner");
        });
        StoredQuery row = stored.get();
        assertThat(row.userUuid()).isEqualTo(requests.get(winner).userUuid());
        assertThat(row.consents()).containsExactlyEntriesOf(requests.get(winner).consents());
        assertThat(runs.get()).singleElement().satisfies(run -> {
            assertThat(run.getConsents()).containsExactlyEntriesOf(requests.get(winner).consents());
            assertThat(run.getRunId()).isEqualTo(row.runId());
        });
    }

    /**
     * Checks that a row submitted a second time while an update for its first run was in flight reports the second run: pending, not ready,
     * under the second run's consents, with the second run still open.
     *
     * @param firstRun the id of the run the update named
     * @param secondConsents the consents the second save sent
     * @param stored the row as read after both writers finished
     * @param runs the runs of the row, oldest first
     */
    static void assertTheSecondRunStands(UUID firstRun, Map<String, List<String>> secondConsents, StoredQuery stored, List<QueryRun> runs) {
        assertThat(runs).hasSize(2);
        assertThat(runs.getFirst().getRunId()).isEqualTo(firstRun);
        assertThat(runs.getLast().getConsents()).containsExactlyEntriesOf(secondConsents);
        assertThat(stored.runId()).isEqualTo(runs.getLast().getRunId());
        assertThat(stored.consents()).containsExactlyEntriesOf(runs.getLast().getConsents());
        assertThat(stored.consents()).isNotEqualTo(runs.getFirst().getConsents());
        assertThat(stored.status()).isEqualTo("PENDING");
        assertThat(stored.readyTime()).isNull();
        assertThat(runs.getFirst().getStatus()).isEqualTo(PicSureStatus.AVAILABLE);
        assertThat(runs.getLast().getStatus()).isNull();
        assertThat(runs.getLast().getCompletedAt()).isNull();
    }

    /**
     * Checks one round of two racing saves onto a stored row: both were stored, the two runs of this round carry the consents of the two
     * requests in either order, no two runs share a submit time, and the row carries the consents and the id of the run that reads back as
     * the latest.
     *
     * @param round the number of rounds run so far, counting this one
     * @param requests the two requests of this round
     * @param outcomes how each save of this round ended
     * @param stored the row as read after the round
     * @param runs every run of the row, oldest first
     * @param latest the run the repository reports as the latest
     */
    static void assertRunsAreOrdered(
        int round, List<SaveQueryRequest> requests, List<SaveOutcome> outcomes, StoredQuery stored, List<QueryRun> runs, QueryRun latest
    ) {
        assertThat(outcomes).as("round %s", round).allSatisfy(outcome -> assertThat(outcome.failure()).isNull());
        assertThat(runs).as("round %s", round).hasSize(1 + 2 * round);
        assertThat(runs.subList(runs.size() - 2, runs.size())).as("round %s", round).extracting(QueryRun::getConsents)
            .containsExactlyInAnyOrderElementsOf(requests.stream().map(SaveQueryRequest::consents).toList());
        assertThat(runs).as("round %s", round).extracting(QueryRun::getSubmittedAt).doesNotHaveDuplicates();
        assertThat(latest.getRunId()).as("round %s", round).isEqualTo(runs.getLast().getRunId());
        assertThat(stored.runId()).as("round %s", round).isEqualTo(latest.getRunId());
        assertThat(stored.consents()).as("round %s", round).containsExactlyEntriesOf(latest.getConsents());
    }
}
