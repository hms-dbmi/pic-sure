package edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.config;

import org.springframework.context.annotation.Import;

import edu.harvard.hms.dbmi.avillach.commons.html.SanitizedHtmlRequestBodyAdvice;

/** Imports the advice the way a service's application class does. */
@Import(SanitizedHtmlRequestBodyAdvice.class)
public class AdviceImport {}
