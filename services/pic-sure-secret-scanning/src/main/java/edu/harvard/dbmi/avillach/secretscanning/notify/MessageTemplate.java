package edu.harvard.dbmi.avillach.secretscanning.notify;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A plain-text message read from a classpath file whose first line is {@code Subject: ...}, followed by a blank line and the body.
 * {@code {name}} in either part is replaced by the value of that name. Loading fails when the file is missing, has the wrong shape or names
 * a value the message is not given, so a bad template stops startup instead of an alert.
 *
 * @param subject the subject line, with placeholders
 * @param body the body, with placeholders
 */
record MessageTemplate(String subject, String body) {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9]+)}");
    private static final String SUBJECT = "Subject: ";

    static MessageTemplate load(String resource, Set<String> names) {
        String text;
        try {
            text = new ClassPathResource(resource).getContentAsString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the message template " + resource, e);
        }
        String[] parts = text.split("\n", 3);
        if (parts.length < 3 || !parts[0].startsWith(SUBJECT) || !parts[1].isBlank()) {
            throw new IllegalStateException(
                "The message template " + resource + " must start with a 'Subject: ' line, then a blank line, then the body"
            );
        }
        MessageTemplate template = new MessageTemplate(parts[0].substring(SUBJECT.length()).strip(), parts[2]);
        PLACEHOLDER.matcher(template.subject() + template.body()).results().map(m -> m.group(1)).filter(name -> !names.contains(name))
            .findFirst().ifPresent(name -> {
                throw new IllegalStateException("The message template " + resource + " uses {" + name + "}, which it is not given");
            });
        return template;
    }

    MessageTemplate render(Map<String, String> values) {
        return new MessageTemplate(fill(subject, values), fill(body, values));
    }

    private static String fill(String text, Map<String, String> values) {
        return PLACEHOLDER.matcher(text).replaceAll(m -> Matcher.quoteReplacement(values.get(m.group(1))));
    }
}
