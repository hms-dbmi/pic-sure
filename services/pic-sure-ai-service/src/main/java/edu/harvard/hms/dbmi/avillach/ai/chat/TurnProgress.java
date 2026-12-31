package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * What a running turn has done so far, for the browser to show before the reply. The turn's thread writes it while other requests read it,
 * so every access holds this object's lock. It never holds an output, error text or view content.
 */
public final class TurnProgress {

    /**
     * The progress at one moment.
     *
     * @param cells the cells started so far, in run order
     * @param updates the assistant's messages so far, in the order sent
     */
    @Schema(name = "TurnProgress", description = "What a turn that is still running has done so far.")
    public record View(
        @Schema(description = "The cells started so far, in run order.") List<ProgressCell> cells,
        @Schema(description = "The assistant's messages so far, in the order sent.") List<TurnUpdate> updates
    ) implements TurnAnswer {

        boolean isEmpty() {
            return cells.isEmpty() && updates.isEmpty();
        }
    }

    private final Object lock = new Object();
    /** By index, so {@link #cellStarted}'s result stays valid; a cell that could not run is null. */
    private final List<ProgressCell> cells = new ArrayList<>();
    private final List<TurnUpdate> updates = new ArrayList<>();

    /** @return the cell's index, to pass to {@link #cellFinished} or {@link #cellFailed} */
    int cellStarted(String code) {
        synchronized (lock) {
            cells.add(ProgressCell.running(code));
            return cells.size() - 1;
        }
    }

    void cellFinished(int index, CellEntry cell) {
        synchronized (lock) {
            cells.set(index, ProgressCell.done(cell));
        }
    }

    /** Removes a cell the workbench could not run: like the final reply, the progress lists only cells that ran. */
    void cellFailed(int index) {
        synchronized (lock) {
            cells.set(index, null);
        }
    }

    void update(String text) {
        synchronized (lock) {
            updates.add(new TurnUpdate(text));
        }
    }

    View snapshot() {
        synchronized (lock) {
            return new View(cells.stream().filter(Objects::nonNull).toList(), List.copyOf(updates));
        }
    }
}
