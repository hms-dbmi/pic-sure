package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Holds each owner's most recent views in memory, never on disk. An owner keeps at most {@code perOwner} views and about
 * {@code maxBytesPerOwner} characters of them; past either, the oldest go first. The newest view is always kept, so one large cell is still
 * shown (the runner's output cap bounds it).
 */
public final class InMemoryViewSink implements ViewSink {

    private record Entry(String sessionId, UiView view, long size) {
    }

    private final int perOwner;
    private final long maxBytesPerOwner;
    private final ConcurrentMap<String, Map<String, Entry>> byOwner = new ConcurrentHashMap<>();

    public InMemoryViewSink(int perOwner) {
        this(perOwner, Long.MAX_VALUE);
    }

    public InMemoryViewSink(int perOwner, long maxBytesPerOwner) {
        if (perOwner < 1) {
            throw new IllegalArgumentException("views-per-owner (AI_WORKBENCH_VIEWS_PER_OWNER) must be at least 1.");
        }
        if (maxBytesPerOwner < 1) {
            throw new IllegalArgumentException("view.bytes-per-owner (AI_WORKBENCH_VIEW_BYTES_PER_OWNER) must be at least 1.");
        }
        this.perOwner = perOwner;
        this.maxBytesPerOwner = maxBytesPerOwner;
    }

    @Override
    public String put(String owner, String sessionId, UiView view) {
        Objects.requireNonNull(sessionId);
        String ref = UUID.randomUUID().toString();
        long size = view.approximateSize();
        // All changes happen inside compute, so a map emptied by dropAll cannot be removed while a put is adding to it.
        byOwner.compute(owner, (o, existing) -> {
            Map<String, Entry> views = existing == null ? new LinkedHashMap<>() : existing;
            synchronized (views) {
                views.put(ref, new Entry(sessionId, view, size));
                long total = views.values().stream().mapToLong(Entry::size).sum();
                while (views.size() > 1 && (views.size() > perOwner || total > maxBytesPerOwner)) {
                    var oldest = views.entrySet().iterator();
                    total -= oldest.next().getValue().size();
                    oldest.remove();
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

    @Override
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
