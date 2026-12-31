package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;

/**
 * Where model-written Python runs: one session per owner ({@code CallerContext#owner()}), which holds the loaded data, and one Python
 * kernel per conversation inside it, so an owner's conversations share the data but not each other's variables. The chat loop depends on
 * this interface only; {@code sbx-runner} provides the real implementation, and tests use a fake. An implementation hands back gated views
 * and references, never rows and never the full results the browser shows.
 *
 * <p>Implementations own the session lifecycle and must expire a session that has not been used for longer than the conversation idle
 * timeout ({@code picsure.ai.conversation.idle-timeout}). The chat calls {@link #close} when a caller's conversations are dropped, but that
 * is a fast path only: the conversations are held in memory, so a restart or a caller who never had a conversation stored leaves sessions
 * nobody will close. A conversation's kernel that is no longer used is reclaimed by the same expiry, and an implementation should bound the
 * kernels it keeps per owner: conversation ids come from the client, and the chat does not tell the workbench when a conversation is
 * evicted. {@link #close} is called from a background thread, possibly concurrently for different owners, and must not throw for an owner
 * with no session.
 */
public interface AnalysisWorkbench {

    /**
     * Runs one cell of Python in the conversation's kernel, starting the owner's session and the kernel if there are none.
     *
     * @param owner the session's owner
     * @param conversationId the conversation whose kernel runs the cell
     * @param code the cell's source
     * @param timeout the longest the cell may run; the implementation enforces it. A cell that times out must leave the kernel idle (stop
     *        the cell or restart the kernel), since the chat does not reset it unless the whole turn fails
     * @param maxKernelsPerOwner the most kernels to keep for this owner, which is the most conversations the chat keeps for them. Starting
     *        a kernel past it evicts the owner's least recently used one, whose conversation then gets a fresh kernel (and loses its
     *        variables, not the loaded data) the next time it runs code. Sent on every call so the chat's setting is the only one
     * @return the cell's outcome. A cell error or timeout is a result, not an exception: put the error text in the view and set
     *         {@link CellResult#outcome()} to {@link CellOutcome#ERRORED} or {@link CellOutcome#TIMED_OUT}; the chat stores that outcome
     * @throws WorkbenchException when the workbench itself fails or cannot be reached
     */
    CellResult run(String owner, String conversationId, String code, Duration timeout, int maxKernelsPerOwner);

    /**
     * @param owner the session's owner
     * @return the columns and types of the data the owner's session has loaded
     * @throws WorkbenchException when the workbench itself fails or cannot be reached
     */
    DataSchema schema(String owner);

    /**
     * Ends the owner's session and deletes what it holds. A no-op when there is none.
     *
     * @param owner the session's owner
     */
    void close(String owner);

    /**
     * Restarts the conversation's Python kernel, dropping every variable and change the earlier cells made, and keeps everything else: the
     * session, the loaded data, the files, and the owner's other conversations' kernels. Quick by design, so the chat can call it after a
     * failed turn without paying to set the session up again. A no-op when there is no such kernel.
     *
     * @param owner the session's owner
     * @param conversationId the conversation whose kernel is restarted
     */
    void resetKernel(String owner, String conversationId);

    /**
     * Ends every session and deletes everything they hold. Called when the service shuts down, which is how switching the workbench off (a
     * restart) closes the sessions. A no-op when there are none, and it must not throw.
     */
    void closeAll();
}
