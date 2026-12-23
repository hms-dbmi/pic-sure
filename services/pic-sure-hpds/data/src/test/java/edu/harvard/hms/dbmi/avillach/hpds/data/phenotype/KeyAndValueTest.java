package edu.harvard.hms.dbmi.avillach.hpds.data.phenotype;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KeyAndValueTest {

    @Test
    void holdsKeyValueAndTimestamp() {
        KeyAndValue<String> entry = new KeyAndValue<String>().setKey(7).setValue("a");
        entry.setTimestamp(10L);

        assertEquals(7, entry.getKey());
        assertEquals("a", entry.getValue());
        assertEquals(10L, entry.getTimestamp());
        assertEquals(new KeyAndValue<>(7, "a", 10L), entry);
        assertEquals(new KeyAndValue<>(7, "a", 10L).hashCode(), entry.hashCode());
    }

    @Test
    void comparesByKey() {
        assertTrue(new KeyAndValue<>(1, "z").compareTo(new KeyAndValue<>(2, "a")) < 0);
        assertEquals(0, new KeyAndValue<>(3, "a").compareTo(new KeyAndValue<>(3, "b")));
    }

    @Test
    void timestampDefaultsToMinValue() {
        assertEquals(Long.MIN_VALUE, new KeyAndValue<>(1, "a").getTimestamp());
    }
}
