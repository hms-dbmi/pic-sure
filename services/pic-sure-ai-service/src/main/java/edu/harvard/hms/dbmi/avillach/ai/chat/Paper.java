package edu.harvard.hms.dbmi.avillach.ai.chat;

import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;

/**
 * The paper a researcher attached to a conversation.
 *
 * @param id names it in chat requests, so a message says which paper it was sent with
 * @param text what was read from the file; untrusted
 */
public record Paper(String id, PaperText text) {
}
