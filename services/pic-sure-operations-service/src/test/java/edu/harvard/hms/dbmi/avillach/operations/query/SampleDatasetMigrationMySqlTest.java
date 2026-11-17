package edu.harvard.hms.dbmi.avillach.operations.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Applies the operations migration set to a real MySQL and proves what V10 and V11 leave behind. Each test starts from an empty schema,
 * runs V1 to V9 as whole scripts so the server sees them as a migration tool would send them, seeds two queries and the two named datasets
 * that point at them as the stack before V10 would have written them, and then runs V10 and V11. V11 holds only the foreign keys to the
 * general query, so one test stops after V10 to prove the schema is usable without them. Statements that stand in for the stack before V10
 * name only columns that existed in V9.
 */
@Testcontainers(disabledWithoutDocker = true)
class SampleDatasetMigrationMySqlTest {

    private static final Path MIGRATIONS = Path.of("db", "sql");
    private static final Pattern MIGRATION_FILE = Pattern.compile("V(\\d+)__.+\\.sql");
    private static final int SAMPLE_DATASET_VERSION = 10;
    private static final int FOREIGN_KEY_VERSION = 11;
    private static final String STARTED_QUERY_START_TIME = "2026-01-02 03:04:05.678";

    private static final UUID STARTED_QUERY = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final UUID UNSTARTED_QUERY = UUID.fromString("00000000-0000-0000-0000-0000000000a2");
    private static final UUID STARTED_DATASET = UUID.fromString("00000000-0000-0000-0000-0000000000b1");
    private static final UUID UNSTARTED_DATASET = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-0000000000c1");

    @Container
    static final MySQLContainer<?> MYSQL =
        new MySQLContainer<>("mysql:8.4").withDatabaseName("picsure").withUrlParam("allowMultiQueries", "true");

    private SingleConnectionDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void migrateSeededSchema() throws Exception {
        dataSource = new SingleConnectionDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(), true);
        jdbc = new JdbcTemplate(dataSource);
        migrateSeededSchemaThrough(FOREIGN_KEY_VERSION);
    }

    @AfterEach
    void closeConnection() {
        dataSource.destroy();
    }

    @Test
    void v10AloneLeavesAUsableSchemaWithoutTheForeignKeys() throws Exception {
        migrateSeededSchemaThrough(SAMPLE_DATASET_VERSION);
        UUID query = UUID.randomUUID();
        UUID dataset = UUID.randomUUID();
        UUID variant = UUID.randomUUID();
        UUID missingGeneralQuery = UUID.randomUUID();

        assertThat(columnsOf("query_to_variant")).containsExactly("uuid", "user_uuid", "created_at");
        assertThat(columnsOf("query_run"))
            .containsExactly("run_id", "query_uuid", "consents", "trigger", "submitted_at", "completed_at", "status");
        assertThat(columnsOf("query")).contains("user_uuid", "consents", "query_to_variant_uuid", "sample", "result_type", "created_at");
        assertThat(uniqueKeyColumnsOf("query", "unique_query_variant")).containsExactly("query_to_variant_uuid", "sample", "result_type");
        assertThat(columnsOf("named_dataset")).contains("query_to_variant_uuid");
        assertThat(indexesOf("named_dataset"))
            .containsExactlyInAnyOrder("PRIMARY", "unique_queryId_user", "idx_named_dataset_query_to_variant", "idx_named_dataset_queryId");
        assertThat(deleteRulesOf("query")).doesNotContainKey("fk_query_query_to_variant");
        assertThat(deleteRulesOf("named_dataset")).containsOnlyKeys("foreign_queryId");

        insertQueryAsOldStack(query, STARTED_QUERY_START_TIME);
        insertNamedDatasetAsOldStack(dataset, query, "third@example.org");
        insertVariant(variant, missingGeneralQuery, false, "DATAFRAME");

        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM query WHERE uuid = ? AND sample = 0 AND result_type IS NULL AND query_to_variant_uuid IS NULL",
                Integer.class, bytes(query)
            )
        ).isEqualTo(1);
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM named_dataset WHERE uuid = ? AND query_to_variant_uuid IS NULL", Integer.class, bytes(dataset)
            )
        ).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT query_to_variant_uuid FROM query WHERE uuid = ?", byte[].class, bytes(variant)))
            .isEqualTo(bytes(missingGeneralQuery));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query_to_variant", Integer.class)).isZero();
    }

    @Test
    void v11AddsTheForeignKeysToTheGeneralQuery() {
        assertThat(deleteRulesOf("query")).containsEntry("fk_query_query_to_variant", "NO ACTION");
        assertThat(deleteRulesOf("named_dataset")).containsEntry("fk_named_dataset_query_to_variant", "NO ACTION");
    }

    @Test
    void v10AppliesOnTopOfV9() {
        assertThat(columnsOf("query")).contains("user_uuid", "consents");
        assertThat(columnsOf("query_run"))
            .containsExactly("run_id", "query_uuid", "consents", "trigger", "submitted_at", "completed_at", "status");
        assertThat(indexesOf("query")).contains("idx_query_user_uuid");
        assertThat(indexesOf("query_run")).containsExactlyInAnyOrder("PRIMARY", "idx_query_run_query_uuid");
        assertThat(deleteRulesOf("query_run")).containsExactlyInAnyOrderEntriesOf(Map.of("fk_query_run_query", "NO ACTION"));
    }

    @Test
    void v10KeepsNamedDatasetQueryIdRequired() {
        assertThat(
            jdbc.queryForObject(
                "SELECT IS_NULLABLE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA = 'picsure' AND TABLE_NAME = 'named_dataset' AND COLUMN_NAME = 'queryId'",
                String.class
            )
        ).isEqualTo("NO");
        assertThat(deleteRulesOf("named_dataset")).containsOnlyKeys("foreign_queryId", "fk_named_dataset_query_to_variant");
    }

    @Test
    void backfillLeavesUserUuidNull() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query WHERE user_uuid IS NOT NULL OR consents IS NOT NULL", Integer.class))
            .isZero();
    }

    @Test
    void oldStackInsertWithoutNewColumnsStillWorks() {
        UUID query = UUID.randomUUID();
        UUID dataset = UUID.randomUUID();

        insertQueryAsOldStack(query, STARTED_QUERY_START_TIME);
        insertNamedDatasetAsOldStack(dataset, query, "third@example.org");

        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM query WHERE uuid = ? AND user_uuid IS NULL AND consents IS NULL", Integer.class, bytes(query)
            )
        ).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM named_dataset WHERE uuid = ?", Integer.class, bytes(dataset))).isEqualTo(1);
    }

    @Test
    void v10KeepsOneDatasetPerUserOnAQueryAndTheForeignKeyToTheQuery() {
        UUID query = UUID.randomUUID();
        insertQueryAsOldStack(query, STARTED_QUERY_START_TIME);

        insertNamedDatasetAsOldStack(UUID.randomUUID(), query, "third@example.org");

        assertThat(indexesOf("named_dataset")).contains("unique_queryId_user", "idx_named_dataset_queryId");
        assertThatThrownBy(() -> insertNamedDatasetAsOldStack(UUID.randomUUID(), query, "third@example.org"))
            .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("unique_queryId_user");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM named_dataset WHERE queryId = ?", Integer.class, bytes(query))).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM query WHERE uuid = ?", bytes(query)))
            .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("foreign_queryId");
    }

    @Test
    void queryReferencedByQueryRunCannotBeDeleted() {
        UUID ranQuery = UUID.randomUUID();
        insertQueryAsOldStack(ranQuery, null);
        jdbc.update(
            "INSERT INTO query_run (run_id, query_uuid, `trigger`, submitted_at) VALUES (?, ?, 'SUBMIT', NOW(3))", bytes(UUID.randomUUID()),
            bytes(ranQuery)
        );

        assertThatThrownBy(() -> jdbc.update("DELETE FROM query WHERE uuid = ?", bytes(ranQuery)))
            .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_query_run_query");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query_run WHERE query_uuid = ?", Integer.class, bytes(ranQuery))).isEqualTo(1);
    }

    @Test
    void v10AddsTheGeneralQueryTableAndTheVariantColumns() {
        assertThat(columnsOf("query_to_variant")).containsExactly("uuid", "user_uuid", "created_at");
        assertThat(indexesOf("query_to_variant")).containsExactlyInAnyOrder("PRIMARY", "idx_query_to_variant_user_uuid");
        assertThat(columnsOf("query")).contains("query_to_variant_uuid", "sample", "result_type", "created_at");
        assertThat(uniqueKeyColumnsOf("query", "unique_query_variant")).containsExactly("query_to_variant_uuid", "sample", "result_type");
        assertThat(columnsOf("named_dataset")).contains("query_to_variant_uuid");
        assertThat(indexesOf("named_dataset")).contains("idx_named_dataset_query_to_variant");
    }

    @Test
    void oldStackQueryInsertGetsSampleFalseNoTypeAndNoGeneralQuery() {
        UUID query = UUID.randomUUID();

        insertQueryAsOldStack(query, STARTED_QUERY_START_TIME);

        Map<String, Object> inserted = jdbc.queryForMap(
            "SELECT CAST(sample AS UNSIGNED) AS sample, result_type, query_to_variant_uuid FROM query WHERE uuid = ?", bytes(query)
        );
        assertThat(((Number) inserted.get("sample")).intValue()).isZero();
        assertThat(inserted.get("result_type")).isNull();
        assertThat(inserted.get("query_to_variant_uuid")).isNull();
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM query WHERE sample = 0 AND result_type IS NULL AND query_to_variant_uuid IS NULL", Integer.class
            )
        ).isEqualTo(3);
    }

    @Test
    void v10AddsANullableCreationTimeToQueryWithNoDefaultAndNoIndex() {
        Map<String, Object> column = jdbc.queryForMap(
            "SELECT COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS"
                + " WHERE TABLE_SCHEMA = 'picsure' AND TABLE_NAME = 'query' AND COLUMN_NAME = 'created_at'"
        );

        assertThat(String.valueOf(column.get("COLUMN_TYPE"))).isEqualTo("datetime(3)");
        assertThat(column.get("IS_NULLABLE")).isEqualTo("YES");
        assertThat(column.get("COLUMN_DEFAULT")).isNull();
        assertThat(columnsOf("query")).endsWith("result_type", "created_at");
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS"
                    + " WHERE TABLE_SCHEMA = 'picsure' AND TABLE_NAME = 'query' AND COLUMN_NAME = 'created_at'",
                Integer.class
            )
        ).isZero();
    }

    @Test
    void rowsFromBeforeV10AndOldStackInsertsAfterItHaveNoCreationTime() {
        UUID query = UUID.randomUUID();

        insertQueryAsOldStack(query, STARTED_QUERY_START_TIME);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query WHERE created_at IS NULL", Integer.class)).isEqualTo(3);
    }

    @Test
    void creationTimeKeepsItsMilliseconds() {
        UUID query = UUID.randomUUID();
        insertQueryAsOldStack(query, null);

        jdbc.update("UPDATE query SET created_at = '2026-03-04 05:06:07.008' WHERE uuid = ?", bytes(query));

        assertThat(
            jdbc.queryForObject(
                "SELECT DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s.%f') FROM query WHERE uuid = ?", String.class, bytes(query)
            )
        ).isEqualTo("2026-03-04 05:06:07.008000");
    }

    @Test
    void oldStackNamedDatasetInsertLeavesTheGeneralQueryNull() {
        UUID query = UUID.randomUUID();
        UUID dataset = UUID.randomUUID();
        insertQueryAsOldStack(query, null);

        insertNamedDatasetAsOldStack(dataset, query, "third@example.org");

        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM named_dataset WHERE uuid = ? AND query_to_variant_uuid IS NULL", Integer.class, bytes(dataset)
            )
        ).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM named_dataset WHERE query_to_variant_uuid IS NULL", Integer.class))
            .isEqualTo(3);
    }

    @Test
    void variantKeyRefusesASecondRowOfOneVariantUnderOneGeneralQuery() {
        UUID generalQuery = UUID.randomUUID();
        insertGeneralQuery(generalQuery);
        insertVariant(UUID.randomUUID(), generalQuery, true, "DATAFRAME");

        assertThatThrownBy(() -> insertVariant(UUID.randomUUID(), generalQuery, true, "DATAFRAME"))
            .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("unique_query_variant");

        insertVariant(UUID.randomUUID(), generalQuery, false, "DATAFRAME");
        insertVariant(UUID.randomUUID(), generalQuery, true, "DATAFRAME_TIMESERIES");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query WHERE query_to_variant_uuid = ?", Integer.class, bytes(generalQuery)))
            .isEqualTo(3);
    }

    @Test
    void variantKeyAllowsManyRowsWithNoGeneralQuery() {
        insertVariant(UUID.randomUUID(), null, true, "DATAFRAME");
        insertVariant(UUID.randomUUID(), null, true, "DATAFRAME");

        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM query WHERE query_to_variant_uuid IS NULL AND sample = 1 AND result_type = 'DATAFRAME'", Integer.class
            )
        ).isEqualTo(2);
        assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM query WHERE query_to_variant_uuid IS NULL AND sample = 0 AND result_type IS NULL", Integer.class
            )
        ).isEqualTo(2);
    }

    @Test
    void queryRowCannotNameAMissingGeneralQuery() {
        UUID missingGeneralQuery = UUID.randomUUID();

        assertThatThrownBy(() -> insertVariant(UUID.randomUUID(), missingGeneralQuery, false, "DATAFRAME"))
            .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_query_query_to_variant");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query", Integer.class)).isEqualTo(2);
    }

    @Test
    void namedDatasetCannotNameAMissingGeneralQuery() {
        UUID missingGeneralQuery = UUID.randomUUID();
        UUID generalQuery = UUID.randomUUID();
        insertGeneralQuery(generalQuery);

        assertThatThrownBy(() -> nameGeneralQuery(STARTED_DATASET, missingGeneralQuery)).isInstanceOf(DataIntegrityViolationException.class)
            .hasMessageContaining("fk_named_dataset_query_to_variant");

        assertThat(nameGeneralQuery(STARTED_DATASET, generalQuery)).isEqualTo(1);
        assertThat(
            jdbc.queryForObject("SELECT query_to_variant_uuid FROM named_dataset WHERE uuid = ?", byte[].class, bytes(STARTED_DATASET))
        ).isEqualTo(bytes(generalQuery));
    }

    @Test
    void deletingANamedDatasetThatNamesAGeneralQuerySucceeds() {
        UUID generalQuery = UUID.randomUUID();
        insertGeneralQuery(generalQuery);
        nameGeneralQuery(STARTED_DATASET, generalQuery);

        int deleted = jdbc.update("DELETE FROM named_dataset WHERE uuid = ?", bytes(STARTED_DATASET));

        assertThat(deleted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM named_dataset WHERE uuid = ?", Integer.class, bytes(STARTED_DATASET)))
            .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query_to_variant WHERE uuid = ?", Integer.class, bytes(generalQuery)))
            .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM query WHERE uuid = ?", Integer.class, bytes(STARTED_QUERY))).isEqualTo(1);
    }

    /**
     * Rebuilds the schema from nothing: V1 to V9, then the rows the stack before V10 would hold, then V10 up to the given version.
     *
     * @param lastVersion the last migration version to apply, 10 or later
     * @throws IOException when a migration script cannot be read
     */
    private void migrateSeededSchemaThrough(int lastVersion) throws IOException {
        jdbc.execute("DROP DATABASE IF EXISTS `picsure`");
        jdbc.execute("CREATE DATABASE `picsure`");
        jdbc.execute("USE `picsure`");
        for (int version = 1; version < SAMPLE_DATASET_VERSION; version++) {
            applyMigration(version);
        }
        insertQueryAsOldStack(STARTED_QUERY, STARTED_QUERY_START_TIME);
        insertQueryAsOldStack(UNSTARTED_QUERY, null);
        insertNamedDatasetAsOldStack(STARTED_DATASET, STARTED_QUERY, "first@example.org");
        insertNamedDatasetAsOldStack(UNSTARTED_DATASET, UNSTARTED_QUERY, "second@example.org");
        for (int version = SAMPLE_DATASET_VERSION; version <= lastVersion; version++) {
            applyMigration(version);
        }
    }

    private void applyMigration(int version) throws IOException {
        List<Path> matches;
        try (Stream<Path> files = Files.list(MIGRATIONS)) {
            matches = files.filter(file -> versionOf(file) == version).toList();
        }
        assertThat(matches).as("migration files for version %s", version).hasSize(1);
        String script = Files.readString(matches.getFirst());
        jdbc.execute((Statement statement) -> {
            statement.execute(script);
            while (statement.getMoreResults() || statement.getUpdateCount() != -1) {
                statement.getUpdateCount();
            }
            return null;
        });
    }

    private static int versionOf(Path file) {
        Matcher matcher = MIGRATION_FILE.matcher(file.getFileName().toString());
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    private void insertQueryAsOldStack(UUID uuid, String startTime) {
        jdbc.update(
            "INSERT INTO query (uuid, query, readyTime, resourceResultId, startTime, status, resourceId, metadata)"
                + " VALUES (?, ?, NULL, ?, ?, 0, NULL, NULL)",
            bytes(uuid), new byte[] {1, 2, 3}, uuid.toString(), startTime
        );
    }

    private void insertNamedDatasetAsOldStack(UUID uuid, UUID query, String user) {
        jdbc.update(
            "INSERT INTO named_dataset (uuid, queryId, user, name, archived, metadata) VALUES (?, ?, ?, 'cohort', 0, NULL)", bytes(uuid),
            bytes(query), user
        );
    }

    private void insertGeneralQuery(UUID uuid) {
        jdbc.update("INSERT INTO query_to_variant (uuid, user_uuid, created_at) VALUES (?, ?, NOW(3))", bytes(uuid), bytes(OWNER));
    }

    private void insertVariant(UUID uuid, UUID generalQuery, boolean sample, String resultType) {
        jdbc.update(
            "INSERT INTO query (uuid, query, resourceResultId, status, user_uuid, query_to_variant_uuid, sample, result_type)"
                + " VALUES (?, ?, ?, 0, ?, ?, ?, ?)",
            bytes(uuid), new byte[] {1, 2, 3}, uuid.toString(), bytes(OWNER), generalQuery == null ? null : bytes(generalQuery), sample,
            resultType
        );
    }

    private int nameGeneralQuery(UUID dataset, UUID generalQuery) {
        return jdbc.update("UPDATE named_dataset SET query_to_variant_uuid = ? WHERE uuid = ?", bytes(generalQuery), bytes(dataset));
    }

    private List<String> columnsOf(String table) {
        return jdbc.queryForList(
            "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = 'picsure' AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION",
            String.class, table
        );
    }

    private List<String> indexesOf(String table) {
        return jdbc.queryForList(
            "SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = 'picsure' AND TABLE_NAME = ?", String.class,
            table
        );
    }

    private List<String> uniqueKeyColumnsOf(String table, String key) {
        return jdbc.queryForList(
            "SELECT COLUMN_NAME FROM information_schema.STATISTICS"
                + " WHERE TABLE_SCHEMA = 'picsure' AND TABLE_NAME = ? AND INDEX_NAME = ? AND NON_UNIQUE = 0 ORDER BY SEQ_IN_INDEX",
            String.class, table, key
        );
    }

    private Map<String, String> deleteRulesOf(String table) {
        return jdbc.query(
            "SELECT CONSTRAINT_NAME, DELETE_RULE FROM information_schema.REFERENTIAL_CONSTRAINTS"
                + " WHERE CONSTRAINT_SCHEMA = 'picsure' AND TABLE_NAME = ?",
            rs -> {
                Map<String, String> rules = new HashMap<>();
                while (rs.next()) {
                    rules.put(rs.getString(1), rs.getString(2));
                }
                return rules;
            }, table
        );
    }

    private static byte[] bytes(UUID uuid) {
        return ByteBuffer.allocate(16).putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array();
    }
}
