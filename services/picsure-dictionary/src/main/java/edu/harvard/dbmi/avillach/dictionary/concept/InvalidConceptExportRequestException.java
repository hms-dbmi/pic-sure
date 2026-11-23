package edu.harvard.dbmi.avillach.dictionary.concept;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/**
 * Signals an export metadata request the dictionary will not run: a list is missing or holds a null, or there are too many concept paths.
 * Spring answers it with 400. A metadata key the deployment does not allow for export is not one of these. The response names it instead.
 */
@ResponseStatus(HttpStatus.BAD_REQUEST)
public class InvalidConceptExportRequestException extends RuntimeException {

    /**
     * Creates the exception.
     *
     * @param message what makes the request invalid
     */
    public InvalidConceptExportRequestException(String message) {
        super(message);
    }
}
