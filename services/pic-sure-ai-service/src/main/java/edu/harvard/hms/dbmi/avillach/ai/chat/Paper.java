package edu.harvard.hms.dbmi.avillach.ai.chat;

import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;

/**
 * The paper a researcher attached to a conversation.
 *
 * @param id names it in chat requests, so a message says which paper it was sent with
 * @param text what was read from the file; untrusted
 * @param pdf the file's bytes, for drawing its pages; null when images are off, or once {@link PaperStore} has let it go. Not copied
 */
public record Paper(String id, PaperText text, byte[] pdf) {

    /** A paper of which only the text is kept. */
    public Paper(String id, PaperText text) {
        this(id, text, null);
    }

    Paper withoutPdf() {
        return new Paper(id, text);
    }

    int pdfBytes() {
        return pdf == null ? 0 : pdf.length;
    }
}
