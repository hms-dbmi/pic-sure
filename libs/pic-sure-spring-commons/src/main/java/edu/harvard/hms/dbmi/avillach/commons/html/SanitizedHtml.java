package edu.harvard.hms.dbmi.avillach.commons.html;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/**
 * Marks a String that a request carries as HTML, and sanitizes it under {@link #value()} as the request is read, so the service never sees
 * the HTML as posted.
 *
 * <p>On a field or record component of a request body, Jackson reads the value through {@link SanitizedHtmlDeserializer}. On a
 * {@code @RequestBody String} handler parameter, {@link SanitizedHtmlRequestBodyAdvice} sanitizes the body after the message converter
 * reads it, so the service must import that advice. The {@code html-members-are-sanitized} convention rule requires this annotation on
 * every request member that carries HTML.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.PARAMETER})
@JacksonAnnotationsInside
@JsonDeserialize(using = SanitizedHtmlDeserializer.class)
public @interface SanitizedHtml {

    /**
     * @return the allowlist the HTML is reduced to
     */
    HtmlPolicy value();
}
