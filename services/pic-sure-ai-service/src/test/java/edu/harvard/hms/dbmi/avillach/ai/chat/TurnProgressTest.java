package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnProgressTest {

    private final TurnProgress progress = new TurnProgress();

    @Test
    void aCellIsRunningUntilItFinishes() {
        int cell = progress.cellStarted("x");

        assertEquals(List.of(new ProgressCell(null, "python", "x", "running", null, null)), progress.snapshot().cells());

        progress.cellFinished(cell, new CellEntry("cell-1", "python", "x", CellOutcome.SUCCEEDED, "view-1"));

        assertEquals(
            List.of(new ProgressCell("cell-1", "python", "x", "done", CellOutcome.SUCCEEDED, "view-1")), progress.snapshot().cells()
        );
    }

    @Test
    void aCellTheWorkbenchCouldNotRunIsRemoved() {
        int lost = progress.cellStarted("lost");
        progress.cellFailed(lost);
        int kept = progress.cellStarted("kept");

        progress.cellFinished(kept, new CellEntry("cell-1", "python", "kept", CellOutcome.ERRORED, null));

        assertEquals(List.of(new ProgressCell("cell-1", "python", "kept", "done", CellOutcome.ERRORED, null)), progress.snapshot().cells());
    }

    @Test
    void updatesKeepTheirOrder() {
        progress.update("first");
        progress.update("second");

        assertEquals(List.of(new TurnUpdate("first"), new TurnUpdate("second")), progress.snapshot().updates());
    }

    @Test
    void aSnapshotDoesNotChangeAfterItIsTaken() {
        TurnProgress.View before = progress.snapshot();

        progress.cellStarted("x");
        progress.update("later");

        assertTrue(before.cells().isEmpty());
        assertTrue(before.updates().isEmpty());
    }

    @Test
    void aRunningCellsJsonLeavesOutWhatIsNotKnownYet() {
        progress.cellStarted("x");

        JsonNode json = new ObjectMapper().valueToTree(progress.snapshot());

        assertEquals("{\"cells\":[{\"language\":\"python\",\"code\":\"x\",\"status\":\"running\"}],\"updates\":[]}", json.toString());
    }
}
