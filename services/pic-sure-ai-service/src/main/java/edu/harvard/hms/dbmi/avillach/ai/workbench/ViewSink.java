package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.Optional;

/**
 * Where the runner puts each cell's full view. The runner hands back only the reference ({@link CellResult#viewRef()}); the store behind
 * this seam is {@link InMemoryViewSink}, which {@link ViewRenderer} reads from for the browser. A view is held in memory only, never
 * written to disk or a log.
 */
public interface ViewSink {

    /**
     * @param sessionId the sandbox session the view belongs to, so ending one session never drops the views of a later one of the same
     *        owner
     * @return an opaque reference the browser can fetch the view by
     */
    String put(String owner, String sessionId, UiView view);

    /** The view only if it is the owner's and has not been dropped, evicted or ended with its session. */
    Optional<UiView> get(String owner, String ref);

    /** Drops every view of that session of the owner. Called when the session ends in any way. Never throws. */
    void dropAll(String owner, String sessionId);
}
