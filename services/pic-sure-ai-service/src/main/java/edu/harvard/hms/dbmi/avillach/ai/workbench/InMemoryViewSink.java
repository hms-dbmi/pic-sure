package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Holds each owner's most recent views in memory, so the runner works on its own until {@code ui-view-delivery} replaces it. */
public final class InMemoryViewSink implements ViewSink {

    private record Entry(String sessionId, UiView view) {
    }

    private final int perOwner;
    private final ConcurrentMap<String, Map<String, Entry>> byOwner = new ConcurrentHashMap<>();

    public InMemoryViewSink(int perOwner) {
        if (perOwner < 1) {
            throw new IllegalArgumentException("Keep at least one view per owner.");
        }
        this.perOwner = perOwner;
    }

    @Override
    public String put(String owner, String sessionId, UiView view) {
        Objects.requireNonNull(sessionId);
        String ref = UUID.randomUUID().toString();
        // All changes happen inside compute, so a map emptied by dropAll cannot be removed while a put is adding to it.
        byOwner.compute(owner, (o, existing) -> {
            Map<String, Entry> views = existing == null ? new LinkedHashMap<>() : existing;
            synchronized (views) {
                views.put(ref, new Entry(sessionId, view));
                while (views.size() > perOwner) {
                    views.remove(views.keySet().iterator().next());
                }
            }
            return views;
        });
        return ref;
    }

    @Override
    public void dropAll(String owner, String sessionId) {
        byOwner.computeIfPresent(owner, (o, views) -> {
            synchronized (views) {
                views.values().removeIf(entry -> entry.sessionId().equals(sessionId));
                return views.isEmpty() ? null : views;
            }
        });
    }

    public Optional<UiView> get(String owner, String ref) {
        Map<String, Entry> views = byOwner.get(owner);
        if (views == null) {
            return Optional.empty();
        }
        synchronized (views) {
            return Optional.ofNullable(views.get(ref)).map(Entry::view);
        }
    }

    public int count(String owner) {
        Map<String, Entry> views = byOwner.get(owner);
        if (views == null) {
            return 0;
        }
        synchronized (views) {
            return views.size();
        }
    }
}
