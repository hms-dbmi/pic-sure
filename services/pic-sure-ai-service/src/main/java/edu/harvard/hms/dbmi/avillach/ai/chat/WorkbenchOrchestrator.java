package edu.harvard.hms.dbmi.avillach.ai.chat;

/** Runs a chat turn on the workbench endpoint: the same loop as {@link ChatOrchestrator}, with the code-execution tools offered. */
public interface WorkbenchOrchestrator {

    /**
     * @param request the validated chat request
     * @param caller the caller's identity
     * @param progress where the turn records its cells as they start and end
     * @return the response, carrying a reference to each view the turn produced
     */
    ChatResponse handleWorkbench(ChatRequest request, CallerContext caller, TurnProgress progress);

    /** Runs the turn with progress nobody reads. */
    default ChatResponse handleWorkbench(ChatRequest request, CallerContext caller) {
        return handleWorkbench(request, caller, new TurnProgress());
    }
}
