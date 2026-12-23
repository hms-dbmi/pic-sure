package edu.harvard.hms.dbmi.avillach.hpds.data.phenotype;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SummaryColumnMetaFromColumnMetaTest {

    @Test
    void copiesTheGlobalFieldsOfAColumnMeta() {
        ColumnMeta columnMeta = new ColumnMeta().setName("\\sex\\").setWidthInBytes(6).setCategorical(true)
            .setCategoryValues(List.of("female", "male")).setMin(1.0).setMax(2.0).setPatientCount(30).setHasTimestamp(true)
            .setTimestampMin(5L).setTimestampMax(9L);

        SummaryColumnMeta summary = new SummaryColumnMeta(columnMeta);

        SummaryColumnMeta expected = new SummaryColumnMeta().setName("\\sex\\").setWidthInBytes(6).setCategorical(true)
            .setCategoryValues(Set.of("female", "male")).setMin(1.0).setMax(2.0).setPatientCount(30).setHasTimestamp(true)
            .setTimestampMin(5L).setTimestampMax(9L);
        assertEquals(expected, summary);
        assertEquals(expected.hashCode(), summary.hashCode());
        assertEquals(expected.toString(), summary.toString());
        assertTrue(summary.toString().contains("name='\\sex\\'"));
    }

    @Test
    void readsMissingCategoryValuesAsEmpty() {
        assertEquals(Set.of(), new SummaryColumnMeta(new ColumnMeta().setName("\\age\\").setCategoryValues(null)).getCategoryValues());
    }

    @Test
    void differsWhenAnyFieldDiffers() {
        SummaryColumnMeta base = new SummaryColumnMeta().setName("a");
        assertNotEquals(base, new SummaryColumnMeta().setName("b"));
        assertNotEquals(base, null);
        assertNotEquals(base, "a");
    }
}
