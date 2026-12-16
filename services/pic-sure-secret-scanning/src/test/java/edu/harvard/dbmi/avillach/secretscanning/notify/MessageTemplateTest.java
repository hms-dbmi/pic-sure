package edu.harvard.dbmi.avillach.secretscanning.notify;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MessageTemplateTest {

    @Test
    void fillsTheSubjectAndBody() {
        MessageTemplate template = MessageTemplate.load("notify-test/greeting.txt", Set.of("name", "place"));

        assertThat(template.render(Map.of("name", "Ada $1", "place", "the lab")))
            .isEqualTo(new MessageTemplate("Hello Ada $1", "Ada $1 is in the lab.\n"));
    }

    @Test
    void aPlaceholderTheMessageIsNotGivenFailsToLoad() {
        assertThatThrownBy(() -> MessageTemplate.load("notify-test/greeting.txt", Set.of("name")))
            .hasMessage("The message template notify-test/greeting.txt uses {place}, which it is not given");
    }

    @Test
    void aTemplateWithoutASubjectLineFailsToLoad() {
        assertThatThrownBy(() -> MessageTemplate.load("notify-test/no-subject.txt", Set.of()))
            .hasMessageContaining("must start with a 'Subject: ' line");
    }
}
