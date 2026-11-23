package edu.harvard.hms.dbmi.avillach.hpds.processing.dictionary;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * The body the dictionary service's internal export metadata endpoint answers with.
 *
 * @param concepts the concepts the dictionary found for the requested paths
 * @param unservedMetaKeys the requested metadata keys the dictionary is not configured to export, which no concept holds a value for. Empty
 *        when every requested key was served.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConceptExportResponse(List<Concept> concepts, List<String> unservedMetaKeys) {
}
