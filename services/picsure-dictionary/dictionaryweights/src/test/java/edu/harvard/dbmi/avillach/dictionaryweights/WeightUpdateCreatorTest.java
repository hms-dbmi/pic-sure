package edu.harvard.dbmi.avillach.dictionaryweights;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

class WeightUpdateCreatorTest {
    WeightUpdateCreator subject = new WeightUpdateCreator();

    @Test
    void shouldCreateQueryForWeights() {
        List<Weight> weights = List.of(new Weight("TABLE_A.COLUMN", "A"), new Weight("TABLE_B.COLUMN", "B"));

        String actual = subject.createUpdate(weights);

        // Verify setweight structure with tier labels
        Assertions.assertTrue(
            actual.contains("setweight(to_tsvector('english', replace(coalesce(TABLE_A.COLUMN, ''), '_', ' ')), 'A')"),
            "Should contain setweight for TABLE_A.COLUMN with tier A"
        );
        Assertions.assertTrue(
            actual.contains("setweight(to_tsvector('english', replace(coalesce(TABLE_B.COLUMN, ''), '_', ' ')), 'B')"),
            "Should contain setweight for TABLE_B.COLUMN with tier B"
        );
        // Verify fields are concatenated with ||
        Assertions.assertTrue(actual.contains("||"), "Should concatenate tsvectors with ||");
        // Verify underscore replacement uses space (not slash)
        Assertions.assertTrue(actual.contains("'_', ' '"), "Should replace underscores with spaces");
        Assertions.assertFalse(actual.contains("'_', '/'"), "Should not replace underscores with slashes");
        // Verify output is a search_vector, not search_str
        Assertions.assertTrue(actual.contains("AS search_vector"), "Should output as search_vector");
        Assertions.assertFalse(actual.contains("concat("), "Should not use concat (old pattern)");
        // Verify a table's column names and descriptions are available as table_column_str weights
        Assertions.assertTrue(actual.contains("FROM table_column"), "Should join table columns");
        Assertions.assertTrue(actual.contains("AS table_column_str"), "Should expose table columns as table_column_str");
    }
}
