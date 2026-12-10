package edu.harvard.dbmi.avillach.dictionaryweights;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Generates the SQL UPDATE statement that populates the searchable_fields tsvector column on concept_node. Each field is wrapped in
 * {@code setweight(to_tsvector(...), tier)} and concatenated with {@code ||} to produce a single weighted tsvector per concept.
 *
 * <p>Weight tiers (A/B/C/D) control ranking via {@code ts_rank}/{@code ts_rank_cd}: A = highest priority (display name, path, a table's
 * column names), D = lowest (meta values).</p>
 *
 * <p>Underscores in field values are replaced with spaces before tsvector conversion so that terms like {@code pasc_pg2023} are tokenized
 * as two independent terms ({@code pasc}, {@code pg2023}) rather than a single file-path token.</p>
 *
 * <p>Meta values are filtered to a whitelist of searchable keys (description, values, derived_values, variable_type, comment, domain,
 * question, unit) to avoid indexing non-searchable content like DRS URIs or numeric identifiers. The 'values' key is capped at 60k
 * characters to handle imaging datasets with very large categorical value sets.</p>
 *
 * <p>The tsvector is built with the 'english' language configuration to match the query layer's use of {@code to_tsquery('english', ...)}.
 * Without this, the server default ({@code pg_catalog.simple}) applies no stemming, causing mismatches for words like "Coding" (stored as
 * 'coding' but queried as 'code:*').</p>
 */
@Service
public class WeightUpdateCreator {

    private static final Logger LOG = LoggerFactory.getLogger(WeightUpdateCreator.class);
    private static final Pattern SAFE_SQL_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_.]*$");

    /**
     * Builds the UPDATE statement from the given weight configuration. Each weight entry specifies a field name and a tier (A/B/C/D). The
     * field is wrapped in {@code setweight(to_tsvector('english', replace(coalesce(FIELD, ''), '_', ' ')), 'TIER')} and all entries are
     * joined with {@code ||}.
     */
    public String createUpdate(List<Weight> weights) {
        LOG.info("Turning {} weights into a setweight query", weights.size());
        String searchVector = weights.stream().map(w -> {
            if (!SAFE_SQL_IDENTIFIER.matcher(w.key()).matches()) {
                throw new IllegalArgumentException("Unsafe SQL identifier in weight key: " + w.key());
            }
            return "setweight(to_tsvector('english', replace(coalesce(%s, ''), '_', ' ')), '%s')".formatted(w.key(), w.tier());
        }).collect(Collectors.joining(" ||\n            "));
        return """
            UPDATE concept_node
            SET SEARCHABLE_FIELDS = data_table.search_vector
            FROM
            (
                SELECT
                    %s
                    AS search_vector,
                    concept_node.concept_node_id AS search_key
                FROM
                    concept_node
                    LEFT JOIN
                    (
                        SELECT
                            concept_node_id AS id,
                            string_agg(DISTINCT safe_value, ' ') AS values
                        FROM (
                            SELECT concept_node_id, value AS safe_value
                            FROM concept_node_meta
                            WHERE value <> ''
                              AND key IN ('description','derived_values','variable_type','comment','domain','Question','question','unit')
                            UNION ALL
                            SELECT concept_node_id, left(value, 60000) AS safe_value
                            FROM concept_node_meta
                            WHERE value <> '' AND key = 'values'
                        ) AS filtered_meta
                        GROUP BY
                            concept_node_id
                    ) AS concept_node_meta_str ON concept_node_meta_str.id = concept_node.concept_node_id
                    LEFT JOIN
                    (
                        SELECT
                            concept_node_id AS id,
                            string_agg(name || ' ' || display, ' ') AS names,
                            string_agg(description, ' ') AS descriptions
                        FROM table_column
                        GROUP BY concept_node_id
                    ) AS table_column_str ON table_column_str.id = concept_node.concept_node_id
                    LEFT JOIN dataset AS study ON concept_node.dataset_id = study.dataset_id
                    LEFT JOIN concept_node AS parent ON concept_node.parent_id = parent.concept_node_id
                    LEFT JOIN concept_node AS grandparent ON parent.parent_id = grandparent.concept_node_id
                    LEFT JOIN (
                        SELECT
                            dataset_node.name AS NAME,
                            dataset_node.display AS FULL_NAME,
                            dataset_node.concept_path AS CONCEPT_PATH,
                            description_concept_node_meta.VALUE AS DESCRIPTION
                        FROM
                            concept_node AS dataset_node
                            JOIN concept_node_meta AS description_concept_node_meta ON description_concept_node_meta.KEY = 'description' AND description_concept_node_meta.concept_node_id = dataset_node.concept_node_id
                    ----------------------------------------------------------------------------------------------------
                    -- This join is saying "find me the concept node that shares the first two nodes of this concept
                    -- and then stops". So for /a/b/c/d/e/f/, it finds concept /a/b/
                    ----------------------------------------------------------------------------------------------------
                    ) AS dataset ON dataset.concept_path = REGEXP_REPLACE(concept_node.concept_path, '(^\\\\[^\\\\]*\\\\[^\\\\]*\\\\)(.*$)', '\\1')
            ) AS data_table
            WHERE concept_node.concept_node_id = data_table.search_key;
            """
            .formatted(searchVector);
    }
}
