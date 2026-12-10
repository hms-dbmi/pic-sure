package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Operator;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilterType;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.TableClause;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.TableWhere;
import edu.harvard.hms.dbmi.avillach.hpds.processing.MissingConsentsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableStoreTest {

    private static final String PATH = "\\study\\MEDICATIONS\\";

    @TempDir
    Path directory;

    @Test
    void noDirectoryMeansNoTables() {
        assertFalse(new TableStore("", true).hasTable(PATH));
        assertFalse(new TableStore(directory.resolve("missing").toString(), true).hasTable(PATH));
    }

    @Test
    void consentsAreRequiredWhenAuthorizationFilteringIsOn() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent, 'x' AS drug", PATH);
        TableStore store = new TableStore(directory.toString(), true);
        PhenotypicFilter filter = filter(new TableClause("drug", Set.of("x"), null, null, null));

        assertThrows(MissingConsentsException.class, () -> store.getPatientIds(filter, Set.of()));
        assertEquals(Set.of(1), store.getPatientIds(filter, Set.of("c1")));
        assertEquals(Set.of(), store.getPatientIds(filter, Set.of("c2")));
    }

    @Test
    void valuesAreParametersNotSql() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent, 'x'' OR 1=1 --' AS drug", PATH);
        TableStore store = new TableStore(directory.toString(), false);

        TableStore.TableQuery query =
            store.toSql(filter(new TableClause("drug", Set.of("y' OR 1=1 --"), null, null, null)), Set.of("c1"), true);

        assertFalse(query.sql().contains("1=1"), query.sql());
        assertTrue(query.parameters().contains("y' OR 1=1 --"));
        assertEquals(
            Set.of(), store.getPatientIds(filter(new TableClause("drug", Set.of("y' OR 1=1 --"), null, null, null)), Set.of("c1"))
        );
    }

    @Test
    void theFirstColumnMustBeAnIntegerPatientId() throws Exception {
        write("t.parquet", "SELECT 'p1' AS patient_id, 'c1' AS consent", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    @Test
    void aFileMustNameItsConceptPath() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent", null);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    @Test
    void twoFilesCannotShareAConceptPath() throws Exception {
        write("a.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent", PATH);
        write("b.parquet", "SELECT 2::INTEGER AS patient_id, 'c1' AS consent", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    @Test
    void unsupportedColumnTypesAreRejected() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent, [10, 20] AS doses", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    @Test
    void dateColumnsAreRejected() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent, DATE '2020-01-01' AS started", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    @Test
    void timestampColumnsFilterByIsoBounds() throws Exception {
        write("t.parquet", """
            SELECT * FROM (VALUES
                (1, 'c1', TIMESTAMPTZ '2019-12-31 23:00:00+00', TIMESTAMP '2019-12-31 23:00:00'),
                (2, 'c1', TIMESTAMPTZ '2020-06-01 00:00:00+00', TIMESTAMP '2020-06-01 00:00:00'),
                (3, 'c1', NULL, NULL)
            ) AS t(patient_id, consent, recorded, local_recorded)
            """, PATH);
        TableStore store = new TableStore(directory.toString(), false);

        for (String column : List.of("recorded", "local_recorded")) {
            assertEquals(Set.of(2), store.getPatientIds(filter(dates(column, "2020-01-01T00:00:00Z", null)), Set.of("c1")), column);
            assertEquals(Set.of(1), store.getPatientIds(filter(dates(column, null, "2019-12-31T23:00:00Z")), Set.of("c1")), column);
            // An offset is converted to UTC: 2020-01-01T01:00+02:00 is 2019-12-31T23:00Z
            assertEquals(Set.of(1, 2), store.getPatientIds(filter(dates(column, "2020-01-01T01:00:00+02:00", null)), Set.of("c1")), column);
            assertEquals(Set.of(3), store.getPatientIds(filter(new TableClause(column, null, null, null, true)), Set.of("c1")), column);
        }
        List<TableClause> invalid = List.of(
            dates("recorded", "2020-01-01", null), dates("recorded", "2020-01-01T00:00:00", null), dates("recorded", "yesterday", null),
            new TableClause("recorded", Set.of("2020-06-01T00:00:00Z"), null, null, null),
            new TableClause("recorded", null, 1.0, null, null)
        );
        for (TableClause clause : invalid) {
            assertThrows(IllegalArgumentException.class, () -> store.validate(filter(clause)), clause.toString());
        }
    }

    @Test
    void minDateAndMaxDateOnlyApplyToTimestamps() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent, 'x' AS drug, 5.0 AS dose", PATH);
        TableStore store = new TableStore(directory.toString(), false);

        assertThrows(IllegalArgumentException.class, () -> store.validate(filter(dates("drug", "2020-01-01T00:00:00Z", null))));
        assertThrows(IllegalArgumentException.class, () -> store.validate(filter(dates("dose", null, "2020-01-01T00:00:00Z"))));
    }

    @Test
    void theConsentColumnMustBeAString() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 1 AS consent", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    private static TableClause dates(String column, String minDate, String maxDate) {
        return new TableClause(column, null, null, null, null, minDate, maxDate);
    }

    private static PhenotypicFilter filter(TableClause... clauses) {
        return new PhenotypicFilter(
            PhenotypicFilterType.TABLE_FILTER, PATH, null, null, null, null, new TableWhere(Operator.AND, List.of(clauses))
        );
    }

    private void write(String name, String select, String conceptPath) throws Exception {
        String metadata = conceptPath == null ? "" : ", KV_METADATA {concept_path: '" + conceptPath + "'}";
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:"); Statement statement = connection.createStatement()) {
            statement.execute("COPY (" + select + ") TO '" + directory.resolve(name) + "' (FORMAT parquet" + metadata + ")");
        }
    }
}
