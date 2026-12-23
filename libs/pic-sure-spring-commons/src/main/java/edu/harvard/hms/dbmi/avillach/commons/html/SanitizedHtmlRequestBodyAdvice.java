package edu.harvard.hms.dbmi.avillach.commons.html;

import java.lang.reflect.Type;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Sanitizes a {@code @RequestBody String} handler parameter that carries {@link SanitizedHtml}, under the policy it names, after the
 * message converter has read the body. A service that annotates such a parameter imports this class, because it lives outside every
 * service's base package and component scanning alone would not register it.
 */
@ControllerAdvice
public class SanitizedHtmlRequestBodyAdvice extends RequestBodyAdviceAdapter {

    /**
     * @return whether the parameter is a String that carries {@link SanitizedHtml}
     */
    @Override
    public boolean supports(MethodParameter parameter, Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        return String.class.equals(targetType) && parameter.hasParameterAnnotation(SanitizedHtml.class);
    }

    /**
     * @return the body sanitized under the parameter's policy
     */
    @Override
    public Object afterBodyRead(
        Object body, HttpInputMessage inputMessage, MethodParameter parameter, Type targetType,
        Class<? extends HttpMessageConverter<?>> converterType
    ) {
        return parameter.getParameterAnnotation(SanitizedHtml.class).value().sanitize((String) body);
    }
}
