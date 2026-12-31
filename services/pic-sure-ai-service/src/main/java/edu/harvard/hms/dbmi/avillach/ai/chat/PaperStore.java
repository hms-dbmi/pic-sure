package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The papers attached to conversations, one each, in this instance's memory. A paper lives exactly as long as its conversation, so there is
 * no timer here: it goes when the {@link ConversationStore} drops the conversation, or when the researcher closes their session. Register
 * the conversation ({@link ConversationStore#open}) before adding its paper, or nothing ever drops it. The PDFs together may take 200 MB;
 * past that the oldest PDF goes, while its text stays, so that paper's pages can no longer be shown.
 */
@Component
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class PaperStore {

    private static final long MAX_PDF_BYTES = 200L * 1024 * 1024;

    /** In the order they were attached. Guarded by this. */
    private final Map<ConversationStore.Key, Paper> papers = new LinkedHashMap<>();
    private final long maxPdfBytes;

    @Autowired
    public PaperStore(ConversationStore conversations) {
        this(conversations, MAX_PDF_BYTES);
    }

    /** @param maxPdfBytes the most all the PDFs together may take */
    PaperStore(ConversationStore conversations, long maxPdfBytes) {
        this.maxPdfBytes = maxPdfBytes;
        conversations.onConversationDropped(this::drop);
    }

    private synchronized void drop(ConversationStore.Key key) {
        papers.remove(key);
    }

    /** @return whether the paper was added; false when the conversation already has one, which is kept */
    public synchronized boolean putIfAbsent(ConversationStore.Key key, Paper paper) {
        if (papers.putIfAbsent(key, paper) != null) {
            return false;
        }
        long total = papers.values().stream().mapToLong(Paper::pdfBytes).sum();
        for (Map.Entry<ConversationStore.Key, Paper> oldest : papers.entrySet()) {
            if (total <= maxPdfBytes) {
                break;
            }
            total -= oldest.getValue().pdfBytes();
            oldest.setValue(oldest.getValue().withoutPdf());
        }
        return true;
    }

    public synchronized Optional<Paper> find(ConversationStore.Key key) {
        return Optional.ofNullable(papers.get(key));
    }

    public synchronized void dropOwner(String owner) {
        papers.keySet().removeIf(key -> key.owner().equals(owner));
    }
}
