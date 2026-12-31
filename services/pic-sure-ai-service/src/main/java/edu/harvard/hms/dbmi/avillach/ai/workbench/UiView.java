package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

/**
 * Everything one cell produced that the researcher's browser may show: the typed messages as the sandbox sent them (so it can hold
 * row-level values the model never sees). A minimal shape for now; {@code ui-view-delivery} owns what is served from it.
 */
public record UiView(List<SandboxMessage> messages) {

    public UiView {
        messages = List.copyOf(messages);
    }
}
