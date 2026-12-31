package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The kernels one sandbox holds, least recently used first. The bridge makes a kernel the first time it is asked to run a cell for it and
 * forgets one that is shut down, so this only has to remember which ones exist, to enforce the cap and the idle expiry.
 */
final class KernelRegistry {

    private final Map<String, Instant> lastUsed = new LinkedHashMap<>();

    /**
     * Marks the kernel as used now, adding it if it is new.
     *
     * @param cap the most kernels the sandbox may hold; a new kernel past it evicts the least recently used one
     * @return the id of the kernel to shut down to make room, or null
     */
    synchronized String touch(String id, int cap, Instant now) {
        if (cap < 1) {
            throw new IllegalArgumentException("The kernel cap must be at least 1.");
        }
        String evicted = null;
        if (lastUsed.containsKey(id)) {
            lastUsed.remove(id);
        } else if (lastUsed.size() >= cap) {
            evicted = lastUsed.keySet().iterator().next();
            lastUsed.remove(evicted);
        }
        lastUsed.put(id, now);
        return evicted;
    }

    synchronized boolean has(String id) {
        return lastUsed.containsKey(id);
    }

    synchronized void remove(String id) {
        lastUsed.remove(id);
    }

    synchronized int size() {
        return lastUsed.size();
    }

    /** @return the kernels whose last use was before {@code cutoff} */
    synchronized List<String> idleSince(Instant cutoff) {
        List<String> idle = new ArrayList<>();
        lastUsed.forEach((id, used) -> {
            if (used.isBefore(cutoff)) {
                idle.add(id);
            }
        });
        return idle;
    }
}
