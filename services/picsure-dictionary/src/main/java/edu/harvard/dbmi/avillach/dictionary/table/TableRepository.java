package edu.harvard.dbmi.avillach.dictionary.table;

import edu.harvard.dbmi.avillach.dictionary.concept.model.Concept;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptShell;
import edu.harvard.dbmi.avillach.dictionary.concept.model.TableConcept;
import edu.harvard.dbmi.avillach.dictionary.util.QueryUtility;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
public class TableRepository {

    private final NamedParameterJdbcTemplate template;

    public TableRepository(NamedParameterJdbcTemplate template) {
        this.template = template;
    }

    public List<TableColumn> getColumns(String dataset, String conceptPath) {
        String sql = """
            SELECT
                table_column.name, table_column.display, table_column.description, table_column.column_type, table_column.nullable,
                table_column.distinct_values, table_column.min_value, table_column.max_value
            FROM
                table_column
                JOIN concept_node ON concept_node.concept_node_id = table_column.concept_node_id
                JOIN dataset ON dataset.dataset_id = concept_node.dataset_id
            WHERE
                concept_node.concept_path = :conceptPath
                AND dataset.REF = :dataset
            ORDER BY table_column.position
            """;
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("conceptPath", conceptPath).addValue("dataset", dataset);
        return template.query(sql, params, (rs, rowNum) -> mapColumn(rs));
    }

    /**
     * For each table, the names of its columns whose name, display or description matches any word of the search, in column order.
     *
     * @param tables the tables on a page of search results
     * @param search the search text, already sanitized by FilterProcessor
     */
    public Map<Concept, List<String>> getMatchedColumns(List<TableConcept> tables, String search) {
        if (tables.isEmpty()) {
            return Map.of();
        }
        // Find the page's tables first, so only their columns are tokenized
        String sql = """
            WITH tables AS MATERIALIZED (
                SELECT concept_node.concept_node_id, concept_node.concept_path, dataset.REF AS dataset
                FROM concept_node JOIN dataset ON dataset.dataset_id = concept_node.dataset_id
                WHERE (concept_node.concept_path, dataset.REF) IN (:pairs)
            )
            SELECT
                tables.dataset, tables.concept_path, table_column.name
            FROM
                tables
                JOIN table_column ON table_column.concept_node_id = tables.concept_node_id
            WHERE
                to_tsvector(
                    'english',
                    replace(table_column.name || ' ' || table_column.display || ' ' || coalesce(table_column.description, ''), '_', ' ')
                ) @@ %s
            ORDER BY tables.concept_path, table_column.position
            """.formatted(QueryUtility.ANY_WORD_TSQUERY_EXPR);
        List<String[]> pairs = tables.stream().map(t -> new String[] {t.conceptPath(), t.dataset()}).toList();
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("pairs", pairs).addValue("search", search.trim());
        Map<Concept, List<String>> matches = new HashMap<>();
        template.query(sql, params, rs -> {
            Concept key = new ConceptShell(rs.getString("concept_path"), rs.getString("dataset"));
            matches.computeIfAbsent(key, k -> new ArrayList<>()).add(rs.getString("name"));
        });
        return matches;
    }

    private static TableColumn mapColumn(ResultSet rs) throws SQLException {
        Array values = rs.getArray("distinct_values");
        return new TableColumn(
            rs.getString("name"), rs.getString("display"), rs.getString("description"), ColumnType.fromStored(rs.getString("column_type")),
            rs.getBoolean("nullable"), values == null ? null : Arrays.asList((String[]) values.getArray()),
            rs.getObject("min_value", Double.class), rs.getObject("max_value", Double.class)
        );
    }
}
