package edu.harvard.dbmi.avillach.dictionary.concept;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportMetadata;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportRequest;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportResponse;
import edu.harvard.dbmi.avillach.dictionary.dataset.DatasetService;

/**
 * Pins how {@link ConceptService} turns the configured export keys into its allowlist: blank entries are dropped and surrounding whitespace
 * is stripped from the rest. A requested key the allowlist does not hold is reported as unserved and never reaches the repository.
 */
@ExtendWith(MockitoExtension.class)
class ConceptServiceExportKeysTest {

    @Mock
    private ConceptRepository conceptRepository;

    @Mock
    private DatasetService datasetService;

    @Mock
    private ConceptDecoratorService conceptDecoratorService;

    private ConceptService serviceAllowing(Set<String> configuredKeys) {
        return new ConceptService(conceptRepository, datasetService, conceptDecoratorService, configuredKeys);
    }

    @Test
    void blankConfiguredEntriesDoNotAllowABlankKey() {
        ConceptService service = serviceAllowing(Set.of("", " ", "drs_uri"));
        when(conceptRepository.getExportMetadata(List.of("a"), List.of())).thenReturn(List.of());

        for (String blankKey : List.of("", " ")) {
            assertEquals(
                new ConceptExportResponse(List.of(), List.of(blankKey)),
                service.exportMetadata(new ConceptExportRequest(List.of("a"), List.of(blankKey))), "'" + blankKey + "'"
            );
        }
        verify(conceptRepository, times(2)).getExportMetadata(List.of("a"), List.of());
        verifyNoMoreInteractions(conceptRepository);
    }

    @Test
    void whitespaceAroundAConfiguredEntryIsStripped() {
        ConceptService service = serviceAllowing(Set.of(" drs_uri "));
        when(conceptRepository.getExportMetadata(List.of("a"), List.of("drs_uri"))).thenReturn(List.of());

        assertEquals(
            new ConceptExportResponse(List.of(), List.of()),
            service.exportMetadata(new ConceptExportRequest(List.of("a"), List.of("drs_uri")))
        );

        verify(conceptRepository).getExportMetadata(List.of("a"), List.of("drs_uri"));
    }

    @Test
    void aDeploymentWithNoExportKeysServesTheConceptsAndReportsDrsUriUnserved() {
        ConceptService service = serviceAllowing(Set.of());
        ConceptExportMetadata row = new ConceptExportMetadata("a", "Display", "dataset", "description", Map.of());
        when(conceptRepository.getExportMetadata(List.of("a"), List.of())).thenReturn(List.of(row));

        assertEquals(
            new ConceptExportResponse(List.of(row), List.of("drs_uri")),
            service.exportMetadata(new ConceptExportRequest(List.of("a"), List.of("drs_uri")))
        );

        verify(conceptRepository).getExportMetadata(List.of("a"), List.of());
        verifyNoMoreInteractions(conceptRepository);
    }
}
