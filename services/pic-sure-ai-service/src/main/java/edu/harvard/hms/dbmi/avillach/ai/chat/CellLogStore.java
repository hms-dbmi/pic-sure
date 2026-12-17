package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.time.Duration;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * The cell logs of every conversation, kept in memory beside the {@link ConversationStore}. A log goes when its owner's conversations are
 * dropped, when it has been idle as long as a conversation may be, or when the store is full.
 */
@Component
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
public class CellLogStore {

    private final Cache<ConversationStore.Key, CellLog> logs;

    /**
     * @param conversations the store whose owner drops clear the logs
     * @param idle how long a log may go unused
     * @param maxLogs the most logs kept
     */
    @Autowired
    public CellLogStore(
        ConversationStore conversations, @Value("${picsure.ai.conversation.idle-timeout}") Duration idle,
        @Value("${picsure.ai.workbench.max-cell-logs:10000}") long maxLogs
    ) {
        this(idle, maxLogs);
        conversations.onOwnerDropped(owner -> logs.asMap().keySet().removeIf(key -> key.owner().equals(owner)));
    }

    /** A store nothing clears but idleness and size, for tests that have no conversation store. */
    public CellLogStore(Duration idle, long maxLogs) {
        this.logs = Caffeine.newBuilder().expireAfterAccess(idle).maximumSize(maxLogs).build();
    }

    /** @return the conversation's log, created when there is none */
    public CellLog forKey(ConversationStore.Key key) {
        return logs.get(key, ignored -> new CellLog());
    }

    /** @return the conversation's log, or empty when none was started */
    public Optional<CellLog> existing(ConversationStore.Key key) {
        return Optional.ofNullable(logs.getIfPresent(key));
    }
}
