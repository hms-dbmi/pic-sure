package edu.harvard.dbmi.avillach.dictionary.concept;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportRequest;
import edu.harvard.dbmi.avillach.dictionary.concept.model.ConceptExportResponse;
import edu.harvard.dbmi.avillach.logging.AuditEvent;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Internal-only concept lookups for trusted services inside the network. Every path under {@code /internal} is gated by
 * {@link edu.harvard.hms.dbmi.avillach.commons.security.InternalTokenFilter}, which requires the {@code X-PIC-SURE-INTERNAL-TOKEN} header,
 * and is not part of the public API or the OpenAPI document.
 */
@Controller
@Hidden
public class InternalConceptController {

    private static final String UNSERVED_META_KEYS_AUDIT_METADATA = "unserved_meta_keys";

    private final ConceptService conceptService;
    private final HttpServletRequest httpRequest;

    /**
     * Creates the controller.
     *
     * @param conceptService the service that validates and runs the lookup
     * @param httpRequest the current request, whose audit event each handler adds metadata to
     */
    public InternalConceptController(ConceptService conceptService, HttpServletRequest httpRequest) {
        this.conceptService = conceptService;
        this.httpRequest = httpRequest;
    }

    /**
     * Returns what an export writes about each requested concept, with metadata keys as stored and without the no-show list applied. HPDS
     * calls it to write the data dictionary table of a PFB export. A requested metadata key the deployment does not allow for export is not
     * an error: the rows come back without it and the answer names it.
     *
     * <p>The audit event of every answered request records those unserved keys as {@code unserved_meta_keys}, a list of key names that is
     * empty when every requested key was served. That is the only trace this service keeps of a request that named a key outside
     * {@code metadata.internal_export_keys}, because the status is 200 either way. A rejected request records nothing under that name.
     *
     * @param request the concept paths and the raw metadata keys to return
     * @return one row per concept found, with a path that matches no concept left out, and the requested metadata keys that were not served
     * @throws InvalidConceptExportRequestException answered as 400, if a list is missing or holds a null, or there are more than
     *         {@value ConceptService#MAX_EXPORT_CONCEPT_PATHS} paths
     */
    @AuditEvent(type = "SEARCH", action = "internal_concept.export_metadata")
    @PostMapping(path = "/internal/concepts/export-metadata")
    public ResponseEntity<ConceptExportResponse> exportMetadata(@RequestBody ConceptExportRequest request) {
        ConceptExportResponse response = conceptService.exportMetadata(request);
        AuditAttributes.putMetadata(httpRequest, UNSERVED_META_KEYS_AUDIT_METADATA, response.unservedMetaKeys());
        return ResponseEntity.ok(response);
    }
}
