package edu.harvard.hms.dbmi.avillach.ai.chat;

/** Runs a chat turn on the workbench endpoint: the same loop as {@link ChatOrchestrator}, with the code-execution tools offered. */
public interface WorkbenchOrchestrator {

    /**
     * @param request the validated chat request
     * @param caller the caller's identity
     * @return the response, carrying a reference to each view the turn produced
     */
    ChatResponse handleWorkbench(ChatRequest request, CallerContext caller);
}
