package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The papers attached to conversations, one each, in this instance's memory. A paper lives exactly as long as its conversation, so there is
 * no timer or limit here: it goes when the {@link ConversationStore} drops the conversation, or when the researcher closes their session.
 * Register the conversation ({@link ConversationStore#open}) before adding its paper, or nothing ever drops it.
 */
@Component
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class PaperStore {

    private final ConcurrentMap<ConversationStore.Key, Paper> papers = new ConcurrentHashMap<>();

    public PaperStore(ConversationStore conversations) {
        conversations.onConversationDropped(papers::remove);
    }

    /** @return whether the paper was added; false when the conversation already has one, which is kept */
    public boolean putIfAbsent(ConversationStore.Key key, Paper paper) {
        return papers.putIfAbsent(key, paper) == null;
    }

    public Optional<Paper> find(ConversationStore.Key key) {
        return Optional.ofNullable(papers.get(key));
    }

    public void dropOwner(String owner) {
        papers.keySet().removeIf(key -> key.owner().equals(owner));
    }
}
