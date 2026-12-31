package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KernelRegistryTest {

    private static final Instant T0 = Instant.parse("2026-12-15T10:00:00Z");
    private final KernelRegistry registry = new KernelRegistry();

    @Test
    void kernelsWithinTheCapEvictNothing() {
        assertNull(registry.touch("a", 2, T0));
        assertNull(registry.touch("b", 2, T0));
        assertEquals(2, registry.size());
    }

    @Test
    void aKernelPastTheCapEvictsTheLeastRecentlyUsed() {
        registry.touch("a", 2, T0);
        registry.touch("b", 2, T0.plusSeconds(1));
        registry.touch("a", 2, T0.plusSeconds(2));
        assertEquals("b", registry.touch("c", 2, T0.plusSeconds(3)));
        assertTrue(registry.has("a") && registry.has("c"));
        assertFalse(registry.has("b"));
    }

    @Test
    void aCapOfOneKeepsOnlyTheNewest() {
        registry.touch("a", 1, T0);
        assertEquals("a", registry.touch("b", 1, T0));
        assertEquals(1, registry.size());
    }

    @Test
    void touchingAKnownKernelNeverEvicts() {
        registry.touch("a", 1, T0);
        assertNull(registry.touch("a", 1, T0.plusSeconds(1)));
    }

    @Test
    void loweringTheCapEvictsOnlyOneAtATimeAndTheCallerKeepsAsking() {
        registry.touch("a", 3, T0);
        registry.touch("b", 3, T0.plusSeconds(1));
        registry.touch("c", 3, T0.plusSeconds(2));
        assertEquals("a", registry.touch("d", 2, T0.plusSeconds(3)));
        assertEquals(3, registry.size(), "the cap is enforced one eviction per new kernel; the next new kernel evicts the next");
        assertEquals("b", registry.touch("e", 2, T0.plusSeconds(4)));
    }

    @Test
    void removeForgetsAKernel() {
        registry.touch("a", 2, T0);
        registry.remove("a");
        registry.remove("never-there");
        assertFalse(registry.has("a"));
    }

    @Test
    void idleSinceListsKernelsNotUsedSinceTheCutoff() {
        registry.touch("old", 5, T0);
        registry.touch("new", 5, T0.plusSeconds(60));
        assertEquals(List.of("old"), registry.idleSince(T0.plusSeconds(30)));
    }

    @Test
    void aCapBelowOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> registry.touch("a", 0, T0));
    }
}
