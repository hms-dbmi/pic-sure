package edu.harvard.hms.dbmi.avillach.commons.html;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Test copy of the spring commons annotation under the same fully qualified name, so HTML fixtures compile without this module
 * depending on an unpublished reactor library.
 */
@Target({ElementType.FIELD, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface SanitizedHtml {}
