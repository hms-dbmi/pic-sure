package edu.harvard.dbmi.avillach.dictionary.concept;

import edu.harvard.dbmi.avillach.dictionary.concept.model.CategoricalConcept;
import edu.harvard.dbmi.avillach.dictionary.concept.model.Concept;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportMetadata;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportRequest;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportResponse;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptMatch;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptShell;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ContinuousConcept;
import edu.harvard.dbmi.avillach.dictionary.dataset.Dataset;
import edu.harvard.dbmi.avillach.dictionary.dataset.DatasetService;
import edu.harvard.dbmi.avillach.dictionary.filter.Filter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class ConceptService {

    /**
     * Largest number of concept paths one export metadata request may carry. Must match {@code DictionaryService.MAX_BATCH_SIZE} in HPDS
     * processing, which this module does not depend on.
     */
    public static final int MAX_EXPORT_CONCEPT_PATHS = 5000;

    private final ConceptRepository conceptRepository;
    private final DatasetService datasetService;
    private final ConceptDecoratorService conceptDecoratorService;
    private final Set<String> internalExportKeys;

    @Autowired
    public ConceptService(
        ConceptRepository conceptRepository, DatasetService datasetService, ConceptDecoratorService conceptDecoratorService,
        @Value("${metadata.internal_export_keys:drs_uri}") Set<String> internalExportKeys
    ) {
        this.conceptRepository = conceptRepository;
        this.datasetService = datasetService;
        this.conceptDecoratorService = conceptDecoratorService;
        this.internalExportKeys =
            internalExportKeys.stream().map(String::strip).filter(key -> !key.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    @Cacheable("concepts")
    public List<Concept> listConcepts(Filter filter, Pageable page) {
        return conceptRepository.getConcepts(filter, page);
    }

    public List<Concept> listDetailedConcepts(Filter filter, Pageable page) {
        List<Concept> concepts = conceptRepository.getConcepts(filter, page);
        Map<Concept, Map<String, String>> metas = conceptRepository.getConceptMetaForConcepts(concepts);
        return concepts.stream().map(concept -> (Concept) switch (concept) {
            case ContinuousConcept cont -> new ContinuousConcept(cont, metas.getOrDefault(cont, Map.of()));
            case CategoricalConcept cat -> new CategoricalConcept(cat, metas.getOrDefault(cat, Map.of()));
            case ConceptShell ignored -> throw new RuntimeException("Concept shell escaped to API");
        }).toList();
    }

    @Cacheable("concepts_count")
    public long countConcepts(Filter filter) {
        return conceptRepository.countConcepts(filter);
    }

    @Cacheable("concepts_term_totals")
    public Map<String, Long> countConceptsByTerm(Filter filter, List<String> terms) {
        return conceptRepository.countConceptsByTerm(filter, terms);
    }

    /**
     * Which terms of the filter's search match each concept of a page.
     *
     * @param concepts the concepts of the page
     * @param terms the terms of the search, in the order to report them
     * @return one match per concept, in page order
     */
    public List<ConceptMatch> conceptMatches(List<Concept> concepts, List<String> terms) {
        return conceptRepository.getConceptMatches(concepts, terms);
    }

    public Optional<Concept> conceptDetail(String dataset, String conceptPath) {
        return getConcept(dataset, conceptPath, true);
    }

    private Optional<Concept> getConcept(String dataset, String conceptPath, boolean addAncestors) {
        Optional<Concept> concept = conceptRepository.getConcept(dataset, conceptPath).map(core -> {
            var meta = conceptRepository.getConceptMeta(dataset, conceptPath);
            return switch (core) {
                case ContinuousConcept cont -> new ContinuousConcept(cont, meta);
                case CategoricalConcept cat -> new CategoricalConcept(cat, meta);
                case ConceptShell ignored -> throw new RuntimeException("Concept shell escaped to API");
            };
        });
        return addAncestors ? concept.map(conceptDecoratorService::populateParentConcepts) : concept;
    }

    public Optional<Concept> conceptTree(String dataset, String conceptPath, int depth) {
        return conceptRepository.getConceptTree(dataset, conceptPath, depth);
    }

    public List<Concept> conceptHierarchy(String dataset, String conceptPath) {
        return conceptRepository.getConceptHierarchy(dataset, conceptPath);
    }


    public List<Concept> allConceptTrees(int depth) {
        return datasetService.getAllDatasets().stream().map(Dataset::ref).map(ref -> conceptTree(ref, null, depth))
            .filter(Optional::isPresent).map(Optional::get).toList();
    }

    public Optional<Concept> conceptDetailWithoutAncestors(String dataset, String conceptPath) {
        return getConcept(dataset, conceptPath, false);
    }

    public List<Concept> conceptsWithDetail(List<String> conceptPaths) {
        return this.conceptRepository.getConceptsByPathWithMetadata(conceptPaths);
    }

    /**
     * Looks up what an export writes about each requested concept, with metadata keys as stored and without the no-show list applied. A
     * requested metadata key that {@code metadata.internal_export_keys} does not list is never looked up. The answer names it instead, so
     * the caller can tell a key this deployment does not export from a key no concept has a value for.
     *
     * @param request the concept paths and the raw metadata keys to return
     * @return one row per concept found, with no rows when no paths were requested and a path that matches no concept left out, together
     *         with the requested metadata keys that were not served
     * @throws InvalidConceptExportRequestException if either list is null or holds a null, or there are more than
     *         {@value #MAX_EXPORT_CONCEPT_PATHS} paths
     */
    public ConceptExportResponse exportMetadata(ConceptExportRequest request) {
        List<String> conceptPaths = request.conceptPaths();
        List<String> metaKeys = request.metaKeys();
        if (conceptPaths == null || metaKeys == null) {
            throw new InvalidConceptExportRequestException("conceptPaths and metaKeys are both required");
        }
        if (conceptPaths.size() > MAX_EXPORT_CONCEPT_PATHS) {
            throw new InvalidConceptExportRequestException(
                "At most " + MAX_EXPORT_CONCEPT_PATHS + " concept paths are allowed in one request but there were " + conceptPaths.size()
            );
        }
        if (conceptPaths.stream().anyMatch(Objects::isNull)) {
            throw new InvalidConceptExportRequestException("conceptPaths must not hold a null");
        }
        if (metaKeys.stream().anyMatch(Objects::isNull)) {
            throw new InvalidConceptExportRequestException("metaKeys must not hold a null");
        }
        List<String> servedMetaKeys = metaKeys.stream().filter(internalExportKeys::contains).toList();
        List<String> unservedMetaKeys = metaKeys.stream().filter(key -> !internalExportKeys.contains(key)).distinct().toList();
        List<ConceptExportMetadata> concepts =
            conceptPaths.isEmpty() ? List.of() : conceptRepository.getExportMetadata(conceptPaths, servedMetaKeys);
        return new ConceptExportResponse(concepts, unservedMetaKeys);
    }
}
