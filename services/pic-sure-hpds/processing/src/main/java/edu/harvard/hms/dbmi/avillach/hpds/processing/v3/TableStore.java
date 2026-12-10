package edu.harvard.hms.dbmi.avillach.hpds.processing.v3;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.TableClause;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.TableWhere;
import edu.harvard.hms.dbmi.avillach.hpds.processing.MissingConsentsException;
import jakarta.annotation.PreDestroy;
import org.duckdb.DuckDBConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Relational tables queried by {@code TABLE_FILTER}. Each table is a parquet file in the table directory. The file's {@code concept_path}
 * metadata names the table, its first column is the HPDS patient id, and its {@code consent} column holds the partition consent of each
 * row. Files are queried in place through DuckDB views.
 */
@Component
public class TableStore {

    private static final Logger log = LoggerFactory.getLogger(TableStore.class);

    public static final String CONCEPT_PATH_METADATA_KEY = "concept_path";

    public static final String CONSENT_COLUMN = "consent";

    enum ColumnType {
        STRING, NUMERIC, BOOLEAN,
        /** A timestamp without a time zone, read as UTC. */
        TIMESTAMP,
        /** A timestamp with a time zone: an instant. */
        TIMESTAMP_TZ;

        boolean isTimestamp() {
            return this == TIMESTAMP || this == TIMESTAMP_TZ;
        }
    }


    record Table(String view, String patientIdColumn, Map<String, ColumnType> columns) {
    }

    /** SQL with its parameters, in order. */
    record TableQuery(String sql, List<Object> parameters) {
    }

    private static final Set<String> INTEGER_TYPES =
        Set.of("TINYINT", "SMALLINT", "INTEGER", "BIGINT", "UTINYINT", "USMALLINT", "UINTEGER", "UBIGINT");

    private static final Set<String> NUMERIC_TYPES = Set.of("FLOAT", "DOUBLE", "HUGEINT", "UHUGEINT");

    private final boolean requireAuthorizationFilter;

    private final DuckDBConnection connection;

    private final Map<String, Table> tables;

    @Autowired
    public TableStore(
        @Value("${HPDS_TABLE_DIRECTORY:}") String tableDirectory,
        @Value("${hpds.requireAuthorizationFilter:true}") boolean requireAuthorizationFilter
    ) {
        this.requireAuthorizationFilter = requireAuthorizationFilter;
        try {
            this.connection = (DuckDBConnection) DriverManager.getConnection("jdbc:duckdb:");
        } catch (SQLException e) {
            throw new IllegalStateException("Could not start DuckDB", e);
        }
        this.tables = tableDirectory == null || tableDirectory.isBlank() ? Map.of() : loadTables(Path.of(tableDirectory));
    }

    private Map<String, Table> loadTables(Path directory) {
        if (!Files.isDirectory(directory)) {
            log.info("Table directory {} does not exist; no tables loaded", directory);
            return Map.of();
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(directory)) {
            files = stream.filter(file -> file.getFileName().toString().endsWith(".parquet")).sorted().toList();
        } catch (IOException e) {
            throw new IllegalStateException("Could not list table directory " + directory, e);
        }
        Map<String, Table> loaded = new HashMap<>();
        for (Path file : files) {
            String view = "table_" + loaded.size();
            Table table = loadTable(file, view);
            String conceptPath = conceptPathOf(file);
            if (loaded.putIfAbsent(conceptPath, table) != null) {
                throw new IllegalStateException("More than one table file has concept path " + conceptPath + ": " + file);
            }
        }
        log.info("Loaded tables: {}", loaded.keySet());
        return Map.copyOf(loaded);
    }

    private String conceptPathOf(Path file) {
        String sql =
            "SELECT decode(value) FROM parquet_kv_metadata(" + literal(file) + ") WHERE decode(key) = '" + CONCEPT_PATH_METADATA_KEY + "'";
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            if (!result.next()) {
                throw new IllegalStateException("Table file " + file + " has no " + CONCEPT_PATH_METADATA_KEY + " metadata");
            }
            return result.getString(1);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read metadata of table file " + file, e);
        }
    }

    private Table loadTable(Path file, String view) {
        Map<String, ColumnType> columns = new LinkedHashMap<>();
        String patientIdColumn = null;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE VIEW " + view + " AS SELECT * FROM read_parquet(" + literal(file) + ")");
            try (ResultSet result = statement.executeQuery("DESCRIBE " + view)) {
                while (result.next()) {
                    String name = result.getString("column_name");
                    String type = result.getString("column_type");
                    if (patientIdColumn == null) {
                        if (!INTEGER_TYPES.contains(type)) {
                            throw new IllegalStateException(
                                "The first column of table file " + file + " must be the integer HPDS patient id, but " + name + " is "
                                    + type
                            );
                        }
                        patientIdColumn = name;
                    } else if (name.equals(CONSENT_COLUMN)) {
                        if (!type.equals("VARCHAR")) {
                            throw new IllegalStateException("Column " + CONSENT_COLUMN + " of table file " + file + " must be VARCHAR");
                        }
                    } else {
                        columns.put(name, columnType(type, name, file));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not load table file " + file, e);
        }
        if (patientIdColumn == null) {
            throw new IllegalStateException("Table file " + file + " has no columns");
        }
        return new Table(view, patientIdColumn, Map.copyOf(columns));
    }

    private static ColumnType columnType(String type, String column, Path file) {
        if (type.equals("VARCHAR")) {
            return ColumnType.STRING;
        }
        if (type.equals("BOOLEAN")) {
            return ColumnType.BOOLEAN;
        }
        if (INTEGER_TYPES.contains(type) || NUMERIC_TYPES.contains(type) || type.startsWith("DECIMAL")) {
            return ColumnType.NUMERIC;
        }
        if (type.equals("TIMESTAMP WITH TIME ZONE")) {
            return ColumnType.TIMESTAMP_TZ;
        }
        // TIMESTAMP and the TIMESTAMP_S/MS/NS precisions
        if (type.startsWith("TIMESTAMP")) {
            return ColumnType.TIMESTAMP;
        }
        throw new IllegalStateException("Column " + column + " of table file " + file + " has unsupported type " + type);
    }

    public boolean hasTable(String conceptPath) {
        return tables.containsKey(conceptPath);
    }

    /**
     * Checks a {@code TABLE_FILTER} against the table's columns.
     *
     * @throws IllegalArgumentException if the table or a column does not exist, or a clause does not fit its column
     */
    public void validate(PhenotypicFilter filter) {
        if (filter.values() != null || filter.min() != null || filter.max() != null) {
            throw new IllegalArgumentException(
                "Table filter with concept path " + filter.conceptPath() + " cannot have values or min/max set; put them in where"
            );
        }
        toSql(filter, Set.of(), false);
    }

    /** Patients in the caller's consents with at least one row of the filter's table that matches its {@code where}. */
    public Set<Integer> getPatientIds(PhenotypicFilter filter, Set<String> consents) {
        TableQuery query = toSql(filter, consents, true);
        Set<Integer> patientIds = new HashSet<>();
        try (
            DuckDBConnection duplicate = (DuckDBConnection) connection.duplicate(); PreparedStatement statement =
                duplicate.prepareStatement(query.sql())
        ) {
            for (int i = 0; i < query.parameters().size(); i++) {
                statement.setObject(i + 1, query.parameters().get(i));
            }
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    patientIds.add(result.getInt(1));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Table query on " + filter.conceptPath() + " failed", e);
        }
        return patientIds;
    }

    TableQuery toSql(PhenotypicFilter filter, Set<String> consents, boolean enforceConsents) {
        Table table = tables.get(filter.conceptPath());
        if (table == null) {
            throw new IllegalArgumentException(filter.conceptPath() + " is not a table");
        }
        List<String> conditions = new ArrayList<>();
        List<Object> parameters = new ArrayList<>();

        if (consents == null || consents.isEmpty()) {
            if (enforceConsents && requireAuthorizationFilter) {
                throw new MissingConsentsException(
                    "User consents must be specified. To allow users access to all data set hpds.requireAuthorizationFilter=false"
                );
            }
        } else {
            conditions.add(identifier(CONSENT_COLUMN) + " IN (" + placeholders(consents.size()) + ")");
            parameters.addAll(consents);
        }

        TableWhere where = filter.where();
        if (where != null && !where.clauses().isEmpty()) {
            List<String> clauses = new ArrayList<>();
            for (TableClause clause : where.clauses()) {
                clauses.add(clauseSql(clause, table, filter.conceptPath(), parameters));
            }
            conditions.add("(" + String.join(" " + where.operator().name() + " ", clauses) + ")");
        }

        String sql = "SELECT DISTINCT " + identifier(table.patientIdColumn()) + " FROM " + table.view()
            + (conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions));
        return new TableQuery(sql, parameters);
    }

    private static String clauseSql(TableClause clause, Table table, String conceptPath, List<Object> parameters) {
        if (clause == null || clause.column() == null) {
            throw new IllegalArgumentException("Every where clause of table " + conceptPath + " must name a column");
        }
        ColumnType type = table.columns().get(clause.column());
        if (type == null) {
            throw new IllegalArgumentException(clause.column() + " is not a column of table " + conceptPath);
        }
        boolean hasValues = clause.values() != null && !clause.values().isEmpty();
        boolean hasRange = clause.min() != null || clause.max() != null;
        boolean hasDateRange = clause.minDate() != null || clause.maxDate() != null;
        boolean hasNullCheck = clause.isNull() != null;
        if ((hasValues ? 1 : 0) + (hasRange ? 1 : 0) + (hasDateRange ? 1 : 0) + (hasNullCheck ? 1 : 0) != 1) {
            throw new IllegalArgumentException(
                "Where clause on column " + clause.column() + " of table " + conceptPath
                    + " must set exactly one of values, min/max, minDate/maxDate or isNull"
            );
        }
        String column = identifier(clause.column());

        if (hasNullCheck) {
            return column + (clause.isNull() ? " IS NULL" : " IS NOT NULL");
        }
        if (hasDateRange != type.isTimestamp()) {
            throw new IllegalArgumentException(
                "Column " + clause.column() + " of table " + conceptPath
                    + (type.isTimestamp() ? " is a timestamp, so it can only use minDate/maxDate or isNull"
                        : " is not a timestamp, so it cannot use minDate/maxDate")
            );
        }
        if (hasDateRange) {
            boolean zoned = type == ColumnType.TIMESTAMP_TZ;
            return range(
                column, utc(clause.minDate(), zoned, clause.column(), conceptPath),
                utc(clause.maxDate(), zoned, clause.column(), conceptPath), parameters
            );
        }
        if (hasRange) {
            if (type != ColumnType.NUMERIC) {
                throw new IllegalArgumentException(
                    "Column " + clause.column() + " of table " + conceptPath + " is not numeric, so it cannot use min/max"
                );
            }
            return range(column, clause.min(), clause.max(), parameters);
        }
        for (String value : clause.values()) {
            parameters.add(parse(value, type, clause.column(), conceptPath));
        }
        return column + " IN (" + placeholders(clause.values().size()) + ")";
    }

    private static Object parse(String value, ColumnType type, String column, String conceptPath) {
        return switch (type) {
            case STRING -> value;
            case NUMERIC -> {
                try {
                    yield Double.parseDouble(value);
                } catch (NumberFormatException | NullPointerException e) {
                    throw new IllegalArgumentException("Column " + column + " of table " + conceptPath + " is numeric, but got " + value);
                }
            }
            case TIMESTAMP, TIMESTAMP_TZ -> throw new IllegalStateException("Timestamp columns take no values");
            case BOOLEAN -> {
                String lower = value == null ? "" : value.toLowerCase(Locale.ROOT);
                if (!lower.equals("true") && !lower.equals("false")) {
                    throw new IllegalArgumentException(
                        "Column " + column + " of table " + conceptPath + " is boolean, so values must be true or false, but got " + value
                    );
                }
                yield Boolean.parseBoolean(lower);
            }
        };
    }

    /** Inclusive bounds; a null bound is left open. Binding typed bounds keeps the column bare, so DuckDB can skip row groups. */
    private static String range(String column, Object min, Object max, List<Object> parameters) {
        List<String> bounds = new ArrayList<>();
        if (min != null) {
            bounds.add(column + " >= ?");
            parameters.add(min);
        }
        if (max != null) {
            bounds.add(column + " <= ?");
            parameters.add(max);
        }
        return "(" + String.join(" AND ", bounds) + ")";
    }

    /**
     * An ISO 8601 timestamp with an offset, such as 2020-01-01T00:00:00Z, in UTC: an OffsetDateTime for a zoned column, or a LocalDateTime
     * for a column without a time zone, which is read as UTC.
     */
    private static Object utc(String timestamp, boolean zoned, String column, String conceptPath) {
        if (timestamp == null) {
            return null;
        }
        try {
            OffsetDateTime instant = OffsetDateTime.parse(timestamp).withOffsetSameInstant(ZoneOffset.UTC);
            return zoned ? instant : instant.toLocalDateTime();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                "Column " + column + " of table " + conceptPath + " needs an ISO 8601 timestamp with an offset, such as "
                    + "2020-01-01T00:00:00Z, but got " + timestamp
            );
        }
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static String identifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static String literal(Path file) {
        return "'" + file.toAbsolutePath().toString().replace("'", "''") + "'";
    }

    @PreDestroy
    public void close() throws SQLException {
        connection.close();
    }
}
