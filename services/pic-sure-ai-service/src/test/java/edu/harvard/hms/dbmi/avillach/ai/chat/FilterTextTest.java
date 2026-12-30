package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import edu.harvard.hms.dbmi.avillach.ai.chat.ProposeQueryInput.Clause;
import edu.harvard.hms.dbmi.avillach.ai.chat.ProposeQueryInput.Filter;
import edu.harvard.hms.dbmi.avillach.ai.chat.ProposeQueryInput.Subquery;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.GenomicFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Operator;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.PhenotypicFilterType;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FilterTextTest {

    private static List<String> of(Clause clause, GenomicFilter... genomic) {
        return FilterText.of(new ProposeQueryInput(List.of(), clause, List.of(genomic)));
    }

    private static Filter age(Double min, Double max, Boolean not) {
        return new Filter(PhenotypicFilterType.FILTER, "\\age\\", null, min, max, not);
    }

    private static final Filter SEX = new Filter(PhenotypicFilterType.FILTER, "\\sex\\", Set.of("Male", "Female"), null, null, null);

    @Test
    void aFilterReadsAsASentence() {
        assertEquals(List.of("`\\age\\` is between 40 and 60.5"), of(age(40.0, 60.5, null)));
        assertEquals(List.of("`\\age\\` is at least 40"), of(age(40.0, null, null)));
        assertEquals(List.of("NOT `\\age\\` is at most 60"), of(age(null, 60.0, true)));
        assertEquals(List.of("`\\sex\\` is one of: `Female`, `Male`"), of(SEX));
        assertEquals(List.of("`\\bmi\\` has a value"), of(new Filter(PhenotypicFilterType.REQUIRED, "\\bmi\\", null, null, null, null)));
    }

    @Test
    void everythingThatMustHoldGetsItsOwnLineAndAnAlternativeStaysOnOne() {
        Clause either = new Subquery(List.of(age(40.0, null, null), SEX), Operator.OR, null);

        assertEquals(
            List.of("`\\age\\` is at most 60", "(`\\age\\` is at least 40 OR `\\sex\\` is one of: `Female`, `Male`)"),
            of(new Subquery(List.of(age(null, 60.0, null), either), Operator.AND, null))
        );
    }

    @Test
    void genomicFiltersFollowAndNoFiltersIsEmpty() {
        assertEquals(
            List.of("`Gene_with_variant` is one of: `FTO`", "`AF` is at most 0.1"),
            of(null, new GenomicFilter("Gene_with_variant", List.of("FTO"), null, null), new GenomicFilter("AF", null, null, 0.1f))
        );
        assertEquals(List.of(), FilterText.of(new ProposeQueryInput(List.of(), null, null)));
    }

    @Test
    void nothingInANameCanEndItsCodeSpan() {
        assertEquals("`` a`b <img> ``", FilterText.code("a`b\n<img>"));
    }
}
