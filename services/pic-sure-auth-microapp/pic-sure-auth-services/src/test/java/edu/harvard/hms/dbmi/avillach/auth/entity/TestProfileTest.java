package edu.harvard.hms.dbmi.avillach.auth.entity;

import org.junit.jupiter.api.Test;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestProfileTest {

    private final TestProfile.ConsentSetJsonConverter converter = new TestProfile.ConsentSetJsonConverter();

    @Test
    void writesAndReadsConsentSet() {
        Set<String> consents = Set.of("phs000001.c1");
        assertEquals("[\"phs000001.c1\"]", converter.convertToDatabaseColumn(consents));
        assertEquals(consents, converter.convertToEntityAttribute(converter.convertToDatabaseColumn(consents)));
    }

    @Test
    void rejectsUnreadableJson() {
        assertThrows(IllegalArgumentException.class, () -> converter.convertToEntityAttribute("not json"));
    }

    @Test
    void rejectsConsentsThatCannotBeWritten() {
        Set<String> unwritable = new AbstractSet<>() {
            @Override
            public Iterator<String> iterator() {
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return true;
                    }

                    @Override
                    public String next() {
                        throw new IllegalStateException("unreadable");
                    }
                };
            }

            @Override
            public int size() {
                return 1;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> converter.convertToDatabaseColumn(unwritable));
    }
}
