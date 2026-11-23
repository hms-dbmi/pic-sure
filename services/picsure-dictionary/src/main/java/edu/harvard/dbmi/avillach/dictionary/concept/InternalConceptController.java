package edu.harvard.dbmi.avillach.dictionary.concept;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportRequest;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportResponse;
import edu.harvard.dbmi.avillach.logging.AuditEvent;
import io.swagger.v3.oas.annotations.Hidden;

/**
 * Internal-only concept lookups for trusted services inside the network. Every path under {@code /internal} is gated by
 * {@link edu.harvard.hms.dbmi.avillach.commons.security.InternalTokenFilter}, which requires the {@code X-PIC-SURE-INTERNAL-TOKEN} header,
 * and is not part of the public API or the OpenAPI document.
 */
@Controller
@Hidden
public class InternalConceptController {

    private final ConceptService conceptService;

    /**
     * Creates the controller.
     *
     * @param conceptService the service that validates and runs the lookup
     */
    public InternalConceptController(ConceptService conceptService) {
        this.conceptService = conceptService;
    }

    /**
     * Returns what an export writes about each requested concept, with metadata keys as stored and without the no-show list applied. HPDS
     * calls it to write the data dictionary table of a PFB export. A requested metadata key the deployment does not allow for export is not
     * an error: the rows come back without it and the answer names it.
     *
     * @param request the concept paths and the raw metadata keys to return
     * @return one row per concept found, with a path that matches no concept left out, and the requested metadata keys that were not served
     * @throws InvalidConceptExportRequestException answered as 400, if a list is missing or holds a null, or there are more than
     *         {@value ConceptService#MAX_EXPORT_CONCEPT_PATHS} paths
     */
    @AuditEvent(type = "SEARCH", action = "internal_concept.export_metadata")
    @PostMapping(path = "/internal/concepts/export-metadata")
    public ResponseEntity<ConceptExportResponse> exportMetadata(@RequestBody ConceptExportRequest request) {
        return ResponseEntity.ok(conceptService.exportMetadata(request));
    }
}
