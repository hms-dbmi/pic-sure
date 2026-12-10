package edu.harvard.dbmi.avillach.dictionary.table;

import edu.harvard.dbmi.avillach.dictionary.concept.ConceptService;
import edu.harvard.dbmi.avillach.dictionary.concept.model.TableConcept;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class TableService {

    private final ConceptService conceptService;
    private final TableRepository tableRepository;

    public TableService(ConceptService conceptService, TableRepository tableRepository) {
        this.conceptService = conceptService;
        this.tableRepository = tableRepository;
    }

    /**
     * @return the table at the path with its columns, or empty when there is no concept there or it is not a table
     */
    public Optional<TableDetail> tableDetail(String dataset, String conceptPath) {
        return conceptService.conceptDetailWithoutAncestors(dataset, conceptPath).filter(TableConcept.class::isInstance)
            .map(TableConcept.class::cast).map(
                table -> new TableDetail(
                    table.conceptPath(), table.name(), table.display(), table.dataset(), table.description(), table.studyAcronym(),
                    table.allowFiltering(), table.meta(), tableRepository.getColumns(dataset, conceptPath)
                )
            );
    }
}
