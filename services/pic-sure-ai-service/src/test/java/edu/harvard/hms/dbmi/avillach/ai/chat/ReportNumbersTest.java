package edu.harvard.hms.dbmi.avillach.ai.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Which decimals a report's text gives that no result shows. */
class ReportNumbersTest {

    private static List<String> notShown(String written, String... shown) {
        return ReportNumbers.notShown(List.of(written), List.of(shown));
    }

    @Test
    void findsNumbersNoResultShows() {
        assertThat(notShown("mean age 46.0 years (SD 17.0), OR = 1.42", "Age: Mean = 46.0, SD = 20.2\\nOR = 1.363"))
            .containsExactly("17.0", "1.42");
    }

    @Test
    void acceptsRoundingAndAShareWrittenAsAPercentage() {
        assertThat(notShown("OR = 1.70, 11.6% and 1.30", "OR = 1.697 share 0.1162 low 1.295")).isEmpty();
    }

    @Test
    void acceptsASignAnExponentAndThousands() {
        assertThat(notShown("coefficient \u22120.006, P = 0.00012, total 1,234.5", "coef = -0.0062, p = 1.2e-04, total 1234.5")).isEmpty();
    }

    @Test
    void leavesWholeNumbersAndThresholdsAlone() {
        assertThat(notShown("95% CI, 12 people, p < 0.0001, p<0.05, p \u2264 0.01", "p = 0.0000")).isEmpty();
    }

    @Test
    void namesANumberOnce() {
        assertThat(notShown("7.5 and again 7.5", "6.7")).containsExactly("7.5");
    }
}
