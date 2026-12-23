package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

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
     * Puts a file in the owner's session, starting the session (not the sandbox container) if there is none. Works at any time, also once
     * the sandbox is running: kernels see the file at once and nothing restarts. A name already in the session is refused, never replaced,
     * and a failed or short load leaves no file under its name, so what the session held before is untouched and stays usable. Size caps
     * belong to the caller ({@code load-cohort}).
     *
     * @param owner the session's owner
     * @param name the file name inside the session folder, such as {@code <query_id>.csv}
     * @param content the CSV bytes, whose first line is the header; closed by this call
     * @return the header's column names, in file order. The first column is taken to be the patient id
     * @throws WorkbenchException when the file name or header is not usable, or the workbench itself fails
     */
    List<String> loadData(String owner, String name, InputStream content);

    /**
     * Makes a file this session already loaded the one run_code and describe_data use, without loading anything. Every file loaded stays in
     * the session until it ends.
     *
     * @param owner the session's owner
     * @param name the file name the earlier {@link #loadData} used
     * @return what the session knows of the file, or empty when it has no such file (including when it has ended)
     */
    default Optional<LoadedFile> useData(String owner, String name) {
        return Optional.empty();
    }

    /**
     * Records how many data rows a file this session loaded holds, for {@link #useData} to return later. The caller counts them as the file
     * streams in; a workbench that does not keep them ignores this.
     */
    default void setRowCount(String owner, String name, long rows) {}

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
     * As {@link #close(String)}, which is for a close the researcher asked for, with the reason the audit log records.
     */
    default void close(String owner, CloseReason reason) {
        close(owner);
    }

    /**
     * @return the id the audit log knows the owner's session by, or empty when there is none
     */
    default Optional<String> sessionId(String owner) {
        return Optional.empty();
    }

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
     * Runs cells again from a clean start, to check that they reproduce: restarts the conversation's kernel, clears the session's scratch
     * folder except the loaded cohort files, then runs the cells in order and keeps only a hash of each cell's output. Nothing computed
     * during the replay is stored, shown or logged. It stops at the first cell that does not succeed.
     *
     * <p>The scratch folder is shared by the owner's conversations, so clearing it removes files another conversation's cells wrote there
     * (not their variables, and not the cohort files).
     *
     * @param owner the session's owner
     * @param conversationId the conversation whose kernel is restarted and runs the cells
     * @param cells the cells to run, in order
     * @param timeout the longest each cell may run, as for {@link #run}
     * @param maxKernelsPerOwner as for {@link #run}
     * @return how each cell ended and the hashes of its output
     * @throws WorkbenchException when the workbench itself fails; a failure that ends the session removes its data
     */
    default ReplayResult replay(String owner, String conversationId, List<ReplayCell> cells, Duration timeout, int maxKernelsPerOwner) {
        throw new WorkbenchException("This workbench cannot replay cells.");
    }

    /**
     * Reads a PDF's text in the owner's sandbox, starting the session and the sandbox if there are none; a cohort loaded later uses the
     * same ones. The PDF is not written to the session folder, and a failure here never ends a session that is already running.
     *
     * @param owner the session's owner
     * @param pdf the file's bytes
     * @param limits what the paper may be; one over a limit is refused, never cut
     * @return the text of each page
     * @throws PaperException when the file is refused
     * @throws WorkbenchException when the workbench itself fails or cannot read papers
     */
    default PaperText readPaper(String owner, byte[] pdf, PaperLimits limits) {
        throw new WorkbenchException("This workbench cannot read papers.");
    }

    /**
     * Draws one page of a PDF in the owner's sandbox, as {@link #readPaper} reads its text: nothing is written to the session folder, and a
     * failure here never ends a session that is already running.
     *
     * @param owner the session's owner
     * @param pdf the file's bytes, already accepted by {@link #readPaper}
     * @param page which page, from 1
     * @param limits how long drawing it may take
     * @return the page as a PNG, checked to be one and within the gate's image size limit
     * @throws WorkbenchException when it could not be drawn
     */
    default byte[] renderPaperPage(String owner, byte[] pdf, int page, PaperLimits limits) {
        throw new WorkbenchException("This workbench cannot draw a paper's pages.");
    }

    /**
     * Ends every session and deletes everything they hold. Called when the service shuts down, which is how switching the workbench off (a
     * restart) closes the sessions. A no-op when there are none, and it must not throw.
     */
    void closeAll();
}
