package edu.harvard.hms.dbmi.avillach.commons.html;

import java.io.IOException;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.deser.std.StringDeserializer;

/**
 * Reads a String the way Jackson's own {@link StringDeserializer} does, then sanitizes it under the policy the property's
 * {@link SanitizedHtml} names. A JSON null stays null, so a {@code @NotNull} constraint still sees it.
 */
public final class SanitizedHtmlDeserializer extends StdScalarDeserializer<String> implements ContextualDeserializer {

    private final HtmlPolicy policy;

    /** Builds the unbound instance Jackson creates from {@link SanitizedHtml}'s meta-annotation before it knows the property. */
    public SanitizedHtmlDeserializer() {
        this(null);
    }

    private SanitizedHtmlDeserializer(HtmlPolicy policy) {
        super(String.class);
        this.policy = policy;
    }

    /**
     * Binds this deserializer to the policy the annotated property names.
     *
     * @param context the deserialization context
     * @param property the property being read
     * @return a deserializer bound to that property's policy
     * @throws JsonMappingException when the property carries no {@link SanitizedHtml}, since an unbound deserializer cannot tell which
     *         allowlist applies
     */
    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) throws JsonMappingException {
        SanitizedHtml annotation = property == null ? null : property.getAnnotation(SanitizedHtml.class);
        if (annotation == null) {
            return context.reportBadDefinition(String.class, "SanitizedHtmlDeserializer is used only through @SanitizedHtml on a property");
        }
        return new SanitizedHtmlDeserializer(annotation.value());
    }

    /**
     * Reads the value as a String and sanitizes it.
     *
     * @param parser the parser, positioned on the value
     * @param context the deserialization context
     * @return the sanitized HTML
     * @throws IOException when the value cannot be read as a String
     */
    @Override
    public String deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        return policy.sanitize(StringDeserializer.instance.deserialize(parser, context));
    }
}
