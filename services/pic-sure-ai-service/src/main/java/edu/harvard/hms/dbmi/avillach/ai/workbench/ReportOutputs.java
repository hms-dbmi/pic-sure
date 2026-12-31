package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Decides which of a cell's outputs may go in a downloaded report, which leaves the system. It starts from what the browser may be shown
 * ({@link ViewRenderer}) and leaves out what {@link ModelViewGate} would hold back from the model as patient-level, and any table or text
 * too long to be a summary. Best effort, like the gate: a chart of one point per patient, or a table with a group of one, passes.
 */
public final class ReportOutputs {

    static final String PATIENT_TEXT = "Printed text left out: it shows rows with the patient ID column.";
    static final String LONG_TEXT = "Printed text left out: it is too long to be a summary.";
    static final String ERROR = "An error message was left out.";
    static final String NOT_CHECKED = "Left out: it could not be checked for patient-level data.";

    private final ViewRenderer renderer;
    private final ModelViewGate gate;

    public ReportOutputs(ViewRenderer renderer, ModelViewGate gate) {
        this.renderer = renderer;
        this.gate = gate;
    }

    /** @return the outputs to put in the report, in order; one that is left out is a {@link CellOutput.WithheldItem} saying why */
    public List<CellOutput.Item> of(UiView view) {
        List<CellOutput.Item> kept = new ArrayList<>();
        for (CellOutput.Item item : renderer.render(view).items()) {
            switch (item) {
                case CellOutput.TextItem text -> {
                    if (!"stderr".equals(text.stream())) {
                        kept.add(text(text, view.patientIdColumn()));
                    }
                }
                case CellOutput.TableItem table -> kept.add(table(table, view.patientIdColumn()));
                case CellOutput.ErrorItem error -> kept.add(new CellOutput.WithheldItem("error", ERROR));
                case CellOutput.FigureItem figure -> kept.add(figure);
                case CellOutput.WithheldItem withheld -> kept.add(withheld);
            }
        }
        return kept;
    }

    /** @return the same limited view the model had when the cell ran, or empty when the patient-id column was not recorded */
    public Optional<ModelView> modelView(UiView view) {
        return view.patientIdColumn() == null ? Optional.empty()
            : Optional.of(gate.view(view.messages(), CellOutcome.SUCCEEDED, view.patientIdColumn()));
    }

    private CellOutput.Item text(CellOutput.TextItem text, String patientIdColumn) {
        if (patientIdColumn == null) {
            return new CellOutput.WithheldItem("text", NOT_CHECKED);
        }
        if (ModelViewGate.showsPatientRowsOf(text.text(), patientIdColumn)) {
            return new CellOutput.WithheldItem("text", PATIENT_TEXT);
        }
        return text.text().length() > gate.limits().maxOutputChars() ? new CellOutput.WithheldItem("text", LONG_TEXT) : text;
    }

    private CellOutput.Item table(CellOutput.TableItem table, String patientIdColumn) {
        if (patientIdColumn == null) {
            return new CellOutput.WithheldItem("table", NOT_CHECKED);
        }
        if (table.columns().stream().anyMatch(column -> ModelViewGate.isPatientId(column.name(), patientIdColumn))) {
            return new CellOutput.WithheldItem("table", "Table left out: it has the patient ID column.");
        }
        int most = gate.limits().tableRowLimit();
        return table.totalRows() > most || table.truncated()
            ? new CellOutput.WithheldItem("table", "Table left out: it has more than " + most + " rows.")
            : table;
    }
}
