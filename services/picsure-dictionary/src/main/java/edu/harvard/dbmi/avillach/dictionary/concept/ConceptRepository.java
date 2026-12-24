package edu.harvard.dbmi.avillach.dictionary.concept;

import edu.harvard.dbmi.avillach.dictionary.concept.model.Concept;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportMetadata;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptMatch;
import edu.harvard.dbmi.avillach.dictionary.filter.Filter;
import edu.harvard.dbmi.avillach.dictionary.filter.QueryParamPair;
import edu.harvard.dbmi.avillach.dictionary.util.MapExtractor;
import edu.harvard.dbmi.avillach.dictionary.util.MapExtractorWithPrettyKeys;
import edu.harvard.dbmi.avillach.dictionary.util.QueryUtility;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;


@Repository
public class ConceptRepository {

    private final NamedParameterJdbcTemplate template;
    private final ConceptRowMapper mapper;
    private final ConceptFilterQueryGenerator filterGen;
    private final ConceptMetaExtractor conceptMetaExtractor;
    private final ConceptResultSetExtractor conceptResultSetExtractor;
    private final ConceptRowWithMetaMapper conceptRowWithMetaMapper;
    private final ConceptExportMetadataRowMapper conceptExportMetadataRowMapper;
    private final List<String> disallowedMetaFields;
    private final Set<String> noShowList;


    @Autowired
    public ConceptRepository(
        NamedParameterJdbcTemplate template, ConceptRowMapper mapper, ConceptFilterQueryGenerator filterGen,
        ConceptMetaExtractor conceptMetaExtractor, ConceptResultSetExtractor conceptResultSetExtractor,
        ConceptRowWithMetaMapper conceptRowWithMetaMapper, ConceptExportMetadataRowMapper conceptExportMetadataRowMapper,
        @Value("${filtering.unfilterable_concepts}") List<String> disallowedMetaFields,
        @Value("#{'${metadata.no_show_list}'}") Set<String> noShowList
    ) {
        this.template = template;
        this.mapper = mapper;
        this.filterGen = filterGen;
        this.conceptMetaExtractor = conceptMetaExtractor;
        this.conceptResultSetExtractor = conceptResultSetExtractor;
        this.conceptRowWithMetaMapper = conceptRowWithMetaMapper;
        this.conceptExportMetadataRowMapper = conceptExportMetadataRowMapper;
        this.disallowedMetaFields = disallowedMetaFields;
        this.noShowList = noShowList;
    }


    @Transactional(readOnly = true)
    public List<Concept> getConcepts(Filter filter, Pageable pageable) {
        template.getJdbcTemplate().execute("SET LOCAL work_mem = '64MB'");
        QueryParamPair filterQ = filterGen.generateFilterQuery(filter, pageable);
        String sql = QueryUtility.ALLOW_FILTERING_Q + ", " + filterQ.query()
            + """
                SELECT
                    concept_node.*,
                    ds.REF as dataset,
                    ds.abbreviation AS studyAcronym,
                    continuous_min.VALUE as min, continuous_max.VALUE as max,
                    categorical_values.VALUE as values,
                    coalesce(allow_filtering.allowFiltering, TRUE) AS allowFiltering,
                    meta_description.VALUE AS description
                FROM
                    concept_node
                    INNER JOIN concepts_filtered_sorted ON concepts_filtered_sorted.concept_node_id = concept_node.concept_node_id
                    LEFT JOIN dataset AS ds ON concept_node.dataset_id = ds.dataset_id
                    LEFT JOIN concept_node_meta AS meta_description ON concept_node.concept_node_id = meta_description.concept_node_id AND meta_description.KEY = 'description'
                    LEFT JOIN concept_node_meta AS continuous_min ON concept_node.concept_node_id = continuous_min.concept_node_id AND continuous_min.KEY = 'min'
                    LEFT JOIN concept_node_meta AS continuous_max ON concept_node.concept_node_id = continuous_max.concept_node_id AND continuous_max.KEY = 'max'
                    LEFT JOIN concept_node_meta AS categorical_values ON concept_node.concept_node_id = categorical_values.concept_node_id AND categorical_values.KEY = 'values'
                    LEFT JOIN allow_filtering ON concept_node.concept_node_id = allow_filtering.concept_node_id
                ORDER BY
                    concepts_filtered_sorted.rank DESC, concept_node.concept_node_id ASC
                """;
        MapSqlParameterSource params = filterQ.params().addValue("disallowed_meta_keys", disallowedMetaFields);

        return template.query(sql, params, mapper);
    }

    @Transactional(readOnly = true)
    public long countConcepts(Filter filter) {
        template.getJdbcTemplate().execute("SET LOCAL work_mem = '64MB'");
        QueryParamPair pair = filterGen.generateCountQuery(filter);
        Long count = template.queryForObject(pair.query(), pair.params(), Long.class);
        return count == null ? 0 : count;
    }

    /**
     * Counts, for each term of the filter's search, the concepts the whole filter matches that also match that term, in one statement.
     *
     * @param filter the filter, whose search holds the terms joined by {@code |}
     * @param terms the terms of that search, in the order to report them
     * @return each term's count in the order given
     */
    @Transactional(readOnly = true)
    public Map<String, Long> countConceptsByTerm(Filter filter, List<String> terms) {
        template.getJdbcTemplate().execute("SET LOCAL work_mem = '64MB'");
        QueryParamPair pair = filterGen.generateTermCountQuery(filter, terms);
        return template.query(pair.query(), pair.params(), rs -> {
            Map<String, Long> totals = new LinkedHashMap<>();
            if (rs.next()) {
                // column 1 is the overall count, which the page already carries
                for (int i = 0; i < terms.size(); i++) {
                    totals.put(terms.get(i), rs.getLong(i + 2));
                }
            }
            return totals;
        });
    }

    /**
     * Finds which terms match each of the given concepts.
     *
     * @param concepts the concepts of a page
     * @param terms the terms of the search, in the order to report them
     * @return one match per concept, in the order given; a concept that is gone matches no term
     */
    @Transactional(readOnly = true)
    public List<ConceptMatch> getConceptMatches(List<Concept> concepts, List<String> terms) {
        if (concepts.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        params.addValue("pairs", concepts.stream().map(c -> new Object[] {c.dataset(), c.conceptPath()}).toList());
        String flags = IntStream.range(0, terms.size()).mapToObj(i -> {
            params.addValue("term_" + i, terms.get(i));
            return "(cn.searchable_fields @@ " + QueryUtility.tsqueryExpr("term_" + i) + ") AS m" + i;
        }).collect(Collectors.joining(", "));
        String sql = """
            SELECT ds.REF AS dataset, cn.concept_path AS concept_path, %s
            FROM concept_node cn
            JOIN dataset ds ON cn.dataset_id = ds.dataset_id
            WHERE (ds.REF, cn.concept_path) IN (:pairs)
            """.formatted(flags);
        Map<List<String>, List<String>> matched = new HashMap<>();
        template.query(sql, params, rs -> {
            List<String> hits = new ArrayList<>();
            for (int i = 0; i < terms.size(); i++) {
                if (rs.getBoolean("m" + i)) {
                    hits.add(terms.get(i));
                }
            }
            matched.put(List.of(rs.getString("dataset"), rs.getString("concept_path")), hits);
        });
        return concepts.stream()
            .map(
                c -> new ConceptMatch(c.dataset(), c.conceptPath(), matched.getOrDefault(List.of(c.dataset(), c.conceptPath()), List.of()))
            ).toList();
    }

    public Optional<Concept> getConcept(String dataset, String conceptPath) {
        String sql = QueryUtility.ALLOW_FILTERING_Q
            + """
                SELECT
                    concept_node.*,
                    ds.REF as dataset,
                    ds.abbreviation AS studyAcronym,
                    continuous_min.VALUE as min, continuous_max.VALUE as max,
                    categorical_values.VALUE as values,
                    coalesce(allow_filtering.allowFiltering, TRUE) AS allowFiltering,
                    meta_description.VALUE AS description
                FROM
                    concept_node
                    LEFT JOIN dataset AS ds ON concept_node.dataset_id = ds.dataset_id
                    LEFT JOIN concept_node_meta AS meta_description ON concept_node.concept_node_id = meta_description.concept_node_id AND meta_description.KEY = 'description'
                    LEFT JOIN concept_node_meta AS continuous_min ON concept_node.concept_node_id = continuous_min.concept_node_id AND continuous_min.KEY = 'min'
                    LEFT JOIN concept_node_meta AS continuous_max ON concept_node.concept_node_id = continuous_max.concept_node_id AND continuous_max.KEY = 'max'
                    LEFT JOIN concept_node_meta AS categorical_values ON concept_node.concept_node_id = categorical_values.concept_node_id AND categorical_values.KEY = 'values'
                    LEFT JOIN allow_filtering ON concept_node.concept_node_id = allow_filtering.concept_node_id
                WHERE
                    concept_node.concept_path = :conceptPath
                    AND ds.REF = :dataset
                """;
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("conceptPath", conceptPath).addValue("dataset", dataset)
            .addValue("disallowed_meta_keys", disallowedMetaFields);
        return template.query(sql, params, mapper).stream().findFirst();
    }

    public Map<String, String> getConceptMeta(String dataset, String conceptPath) {
        String sql = """
            SELECT
                concept_node_meta.KEY, concept_node_meta.VALUE
            FROM
                concept_node
                LEFT JOIN concept_node_meta ON concept_node.concept_node_id = concept_node_meta.concept_node_id
                LEFT JOIN dataset ON concept_node.dataset_id = dataset.dataset_id
            WHERE
                concept_node.concept_path = :conceptPath
                AND concept_node_meta.key NOT IN (:noShowList)
                AND dataset.REF = :dataset
            """;
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("conceptPath", conceptPath).addValue("dataset", dataset)
            .addValue("noShowList", noShowList);
        return template.query(sql, params, new MapExtractorWithPrettyKeys("KEY", "VALUE"));
    }

    public Map<Concept, Map<String, String>> getConceptMetaForConcepts(List<Concept> concepts) {
        String sql = """
            SELECT
                concept_node_meta.KEY, concept_node_meta.VALUE,
                concept_node.CONCEPT_PATH AS concept_path, dataset.REF AS dataset_name
            FROM
                concept_node
                LEFT JOIN concept_node_meta ON concept_node.concept_node_id = concept_node_meta.concept_node_id
                LEFT JOIN dataset ON concept_node.dataset_id = dataset.dataset_id
            WHERE
                (concept_node.CONCEPT_PATH, dataset.REF) IN (:pairs)
                                        AND
                 concept_node_meta.key NOT IN (:noShowList)
            ORDER BY concept_node.CONCEPT_PATH, dataset.REF
            """;
        List<String[]> pairs = concepts.stream().map(c -> new String[] {c.conceptPath(), c.dataset()}).toList();
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("pairs", pairs).addValue("noShowList", noShowList);

        return template.query(sql, params, conceptMetaExtractor);

    }

    public Optional<Concept> getConceptTree(String dataset, String conceptPath, int depth) {
        // if this is for the absolute root of this dataset's ontology, conceptPath
        // will be empty, and we should just find the parentless concept instead.
        String rootConceptMatch =
            StringUtils.hasLength(conceptPath) ? "concept_node.CONCEPT_PATH = :path" : "concept_node.PARENT_ID IS NULL";
        String sql = QueryUtility.ALLOW_FILTERING_Q
            + """
                    , core_query AS (
                        WITH RECURSIVE nodes AS (
                            SELECT
                                concept_node_id, parent_id, 0 AS depth
                            FROM
                                concept_node
                                LEFT JOIN dataset ON concept_node.dataset_id = dataset.dataset_id
                            WHERE
                                %s
                                AND dataset.REF = :dataset
                        UNION
                            SELECT
                                child_nodes.concept_node_id, child_nodes.parent_id, parent_node.depth+ 1
                            FROM
                                concept_node child_nodes
                                INNER JOIN nodes parent_node ON child_nodes.parent_id = parent_node.concept_node_id
                                LEFT JOIN dataset ON child_nodes.dataset_id = dataset.dataset_id
                        )
                        SELECT
                            depth, child_nodes.concept_node_id
                        FROM
                            nodes parent_node
                            INNER JOIN concept_node child_nodes ON child_nodes.parent_id = parent_node.concept_node_id
                        WHERE
                            depth <= :depth
                        UNION
                        SELECT
                            0 as depth, concept_node.concept_node_id
                        FROM
                            concept_node
                            LEFT JOIN dataset ON concept_node.dataset_id = dataset.dataset_id
                        WHERE
                            %s
                            AND dataset.REF = :dataset
                        UNION
                        SELECT
                            -1 as depth, concept_node.concept_node_id
                        FROM
                            concept_node
                        WHERE
                            concept_node.concept_node_id = (
                                SELECT
                                    parent_id
                                FROM
                                    concept_node
                                    LEFT JOIN dataset ON concept_node.dataset_id = dataset.dataset_id
                                WHERE
                                    %s
                                    AND dataset.REF = :dataset
                            )
                        ORDER BY depth ASC
                    )
                    SELECT
                        concept_node.*,
                        ds.REF AS dataset,
                        ds.abbreviation AS studyAcronym,
                        continuous_min.VALUE AS min, continuous_max.VALUE AS max,
                        categorical_values.VALUE AS values,
                        meta_description.VALUE AS description,
                        coalesce(allow_filtering.allowFiltering, TRUE) AS allowFiltering,
                        core_query.depth AS depth,
                        EXISTS (
                            SELECT 1
                            FROM concept_node child_check
                            WHERE child_check.parent_id = concept_node.concept_node_id
                        ) AS hasChildren
                    FROM
                        concept_node
                        INNER JOIN core_query ON concept_node.concept_node_id = core_query.concept_node_id
                        LEFT JOIN dataset AS ds ON concept_node.dataset_id = ds.dataset_id
                        LEFT JOIN concept_node_meta AS meta_description ON concept_node.concept_node_id = meta_description.concept_node_id AND meta_description.KEY = 'description'
                        LEFT JOIN concept_node_meta AS continuous_min ON concept_node.concept_node_id = continuous_min.concept_node_id AND continuous_min.KEY = 'min'
                        LEFT JOIN concept_node_meta AS continuous_max ON concept_node.concept_node_id = continuous_max.concept_node_id AND continuous_max.KEY = 'max'
                        LEFT JOIN concept_node_meta AS categorical_values ON concept_node.concept_node_id = categorical_values.concept_node_id AND categorical_values.KEY = 'values'
                        LEFT JOIN allow_filtering ON concept_node.concept_node_id = allow_filtering.concept_node_id
                    WHERE
                        core_query.depth < :depth
                    ORDER BY LENGTH(concept_node.concept_path)
                """
                .formatted(rootConceptMatch, rootConceptMatch, rootConceptMatch);
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("path", conceptPath).addValue("dataset", dataset)
            .addValue("depth", depth).addValue("disallowed_meta_keys", disallowedMetaFields);

        if (depth < 0) {
            return Optional.empty();
        }

        return Optional.ofNullable(template.query(sql, params, conceptResultSetExtractor));
    }

    public List<Concept> getConceptHierarchy(String dataset, String conceptPath) {
        String sql =
            """
                WITH RECURSIVE nodes AS (
                    SELECT c.concept_node_id, c.parent_id
                    FROM concept_node c
                    LEFT JOIN dataset ON c.dataset_id = dataset.dataset_id
                    WHERE c.concept_path = :path AND dataset.REF = :dataset
                    UNION ALL
                    SELECT c.concept_node_id, c.parent_id
                    FROM concept_node c
                    INNER JOIN nodes n ON n.parent_id = c.concept_node_id
                )
                SELECT
                    concept_node.*,
                    ds.REF as dataset,
                    ds.abbreviation AS studyAcronym,
                    continuous_min.VALUE as min, continuous_max.VALUE as max,
                    categorical_values.VALUE as values,
                    FALSE AS allowFiltering,
                    meta_description.VALUE AS description
                FROM
                    concept_node
                    INNER JOIN nodes n on n.concept_node_id = concept_node.concept_node_id
                    LEFT JOIN dataset AS ds ON concept_node.dataset_id = ds.dataset_id
                    LEFT JOIN concept_node_meta AS meta_description ON concept_node.concept_node_id = meta_description.concept_node_id AND meta_description.KEY = 'description'
                    LEFT JOIN concept_node_meta AS continuous_min ON concept_node.concept_node_id = continuous_min.concept_node_id AND continuous_min.KEY = 'min'
                    LEFT JOIN concept_node_meta AS continuous_max ON concept_node.concept_node_id = continuous_max.concept_node_id AND continuous_max.KEY = 'max'
                    LEFT JOIN concept_node_meta AS categorical_values ON concept_node.concept_node_id = categorical_values.concept_node_id AND categorical_values.KEY = 'values'
                """;
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("path", conceptPath).addValue("dataset", dataset);
        return template.query(sql, params, mapper);
    }


    public List<Concept> getConceptsByPathWithMetadata(List<String> conceptPaths) {
        String sql = QueryUtility.ALLOW_FILTERING_Q + ", "
            + """
                filtered_concepts AS (
                     SELECT
                        concept_node.*
                     FROM
                         concept_node
                     WHERE
                         concept_path IN (:conceptPaths)
                 ),
                 aggregated_meta AS (
                     SELECT
                         concept_node_meta.concept_node_id,
                         json_agg(json_build_object('key', concept_node_meta.key, 'value', concept_node_meta.value)) AS metadata
                     FROM
                         concept_node_meta
                     WHERE
                         concept_node_meta.concept_node_id IN (
                             SELECT concept_node_id FROM filtered_concepts
                         )
                        AND
                        concept_node_meta.key NOT IN (:noShowList)
                     GROUP BY
                         concept_node_meta.concept_node_id
                 )
                 SELECT
                     concept_node.*,
                     ds.REF as dataset,
                     ds.abbreviation AS studyAcronym,
                     continuous_min.VALUE as min, continuous_max.VALUE as max,
                     categorical_values.VALUE as values,
                     coalesce(allow_filtering.allowFiltering, TRUE) AS allowFiltering,
                     meta_description.VALUE AS description,
                     coalesce(aggregated_meta.metadata, '[]'::json) AS metadata
                 FROM
                     filtered_concepts as concept_node
                     LEFT JOIN dataset AS ds ON concept_node.dataset_id = ds.dataset_id
                     LEFT JOIN concept_node_meta AS meta_description ON concept_node.concept_node_id = meta_description.concept_node_id AND meta_description.KEY = 'description'
                     LEFT JOIN concept_node_meta AS continuous_min ON concept_node.concept_node_id = continuous_min.concept_node_id AND continuous_min.KEY = 'min'
                     LEFT JOIN concept_node_meta AS continuous_max ON concept_node.concept_node_id = continuous_max.concept_node_id AND continuous_max.KEY = 'max'
                     LEFT JOIN concept_node_meta AS categorical_values ON concept_node.concept_node_id = categorical_values.concept_node_id AND categorical_values.KEY = 'values'
                     LEFT JOIN allow_filtering ON concept_node.concept_node_id = allow_filtering.concept_node_id
                     LEFT JOIN aggregated_meta ON concept_node.concept_node_id = aggregated_meta.concept_node_id
                """;

        MapSqlParameterSource params = new MapSqlParameterSource().addValue("conceptPaths", conceptPaths)
            .addValue("disallowed_meta_keys", disallowedMetaFields).addValue("noShowList", noShowList);
        return template.query(sql, params, conceptRowWithMetaMapper);
    }

    /**
     * Looks up the display, dataset, description and requested metadata of each given concept path. Both lists are bound as one
     * {@code text[]} parameter each, so the number of paths is not limited by the driver's parameter count. The no-show list is not
     * applied, and {@code description} is read whether or not it was requested.
     *
     * @param conceptPaths the concept paths to look up, where a repeated path yields one row
     * @param metaKeys the raw {@code concept_node_meta} keys to return for each concept
     * @return one row per concept found, ordered by concept path; a path that matches no concept is left out
     */
    public List<ConceptExportMetadata> getExportMetadata(List<String> conceptPaths, List<String> metaKeys) {
        String sql = """
            SELECT
                cn.concept_path, cn.display, ds.ref AS dataset, descr.value AS description,
                coalesce(
                    json_agg(json_build_object('key', m.key, 'value', m.value) ORDER BY m.key) FILTER (WHERE m.key IS NOT NULL),
                    '[]'::json
                ) AS metadata
            FROM
                (SELECT DISTINCT path FROM unnest(CAST(:paths AS text[])) AS all_requested(path)) AS requested
                JOIN concept_node cn ON md5(cn.concept_path) = md5(requested.path) AND cn.concept_path = requested.path
                LEFT JOIN dataset ds ON ds.dataset_id = cn.dataset_id
                LEFT JOIN concept_node_meta descr ON descr.concept_node_id = cn.concept_node_id AND descr.key = 'description'
                LEFT JOIN concept_node_meta m ON m.concept_node_id = cn.concept_node_id AND m.key = ANY(CAST(:metaKeys AS text[]))
            GROUP BY
                cn.concept_node_id, cn.concept_path, cn.display, ds.ref, descr.value
            ORDER BY
                cn.concept_path, cn.concept_node_id
            """;
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("paths", conceptPaths.toArray(String[]::new))
            .addValue("metaKeys", metaKeys.toArray(String[]::new));
        return template.query(sql, params, conceptExportMetadataRowMapper);
    }
}
