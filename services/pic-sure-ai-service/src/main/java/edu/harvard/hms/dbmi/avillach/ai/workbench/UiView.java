package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

/**
 * Everything one cell produced that the researcher's browser may show: the typed messages as the sandbox sent them (so it can hold
 * row-level values the model never sees). What is served from it is decided by {@link ViewRenderer}, and what of it may go in a downloaded
 * report by {@link ReportOutputs}.
 *
 * @param messages the cell's messages, in order
 * @param patientIdColumn the patient-id column's name in the data the cell ran on, or null when it is not known
 */
public record UiView(List<SandboxMessage> messages, String patientIdColumn) {

    /** A view whose patient-id column is not known, so a report leaves out its tables and text. */
    public UiView(List<SandboxMessage> messages) {
        this(messages, null);
    }

    public UiView {
        messages = List.copyOf(messages);
    }

    /** A rough size in characters, for the store's memory budget. */
    long approximateSize() {
        long size = 0;
        for (SandboxMessage message : messages) {
            size += switch (message) {
                case SandboxMessage.Stream stream -> length(stream.text());
                case SandboxMessage.Result result -> result.body() == null ? 0
                    : result.body().isTextual() ? result.body().textValue().length() : result.body().toString().length();
                case SandboxMessage.Error error -> length(error.evalue()) + error.traceback().stream().mapToLong(String::length).sum();
                case SandboxMessage.Unknown unknown -> 0;
            };
        }
        return size;
    }

    private static long length(String text) {
        return text == null ? 0 : text.length();
    }
}
