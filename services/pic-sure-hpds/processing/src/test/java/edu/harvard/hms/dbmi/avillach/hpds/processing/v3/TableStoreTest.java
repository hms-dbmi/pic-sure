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
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 'c1' AS consent, DATE '2020-01-01' AS started", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
    }

    @Test
    void theConsentColumnMustBeAString() throws Exception {
        write("t.parquet", "SELECT 1::INTEGER AS patient_id, 1 AS consent", PATH);
        assertThrows(IllegalStateException.class, () -> new TableStore(directory.toString(), false));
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
