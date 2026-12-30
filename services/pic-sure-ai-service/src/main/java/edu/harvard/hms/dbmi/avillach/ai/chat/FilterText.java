package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.GenomicFilter;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Operator;

/** A query's filters in words, as markdown for a report. Every name and value is a code span, so none is read as markup. */
final class FilterText {

    private FilterText() {}

    /** @return one line for each filter that must hold, or none */
    static List<String> of(ProposeQueryInput query) {
        List<String> lines = new ArrayList<>();
        if (
            query.phenotypicClause() instanceof ProposeQueryInput.Subquery all && all.operator() == Operator.AND
                && !Boolean.TRUE.equals(all.not())
        ) {
            all.phenotypicClauses().forEach(clause -> lines.add(words(clause)));
        } else if (query.phenotypicClause() != null) {
            lines.add(words(query.phenotypicClause()));
        }
        if (query.genomicFilters() != null) {
            for (GenomicFilter filter : query.genomicFilters()) {
                lines.add(code(filter.key()) + " " + matches(filter.values(), number(filter.min()), number(filter.max())));
            }
        }
        return lines;
    }

    private static String words(ProposeQueryInput.Clause clause) {
        return switch (clause) {
            case ProposeQueryInput.Filter filter -> (filter.isNegated() ? "NOT " : "") + code(filter.conceptPath()) + " "
                + matches(filter.values(), number(filter.min()), number(filter.max()));
            case ProposeQueryInput.Subquery subquery -> (Boolean.TRUE.equals(subquery.not()) ? "NOT " : "") + subquery.phenotypicClauses()
                .stream().map(FilterText::words).collect(Collectors.joining(" " + subquery.operator() + " ", "(", ")"));
        };
    }

    private static String matches(Collection<String> values, String min, String max) {
        if (values != null && !values.isEmpty()) {
            return "is one of: " + new TreeSet<>(values).stream().map(FilterText::code).collect(Collectors.joining(", "));
        }
        if (min != null && max != null) {
            return "is between " + min + " and " + max;
        }
        return min != null ? "is at least " + min : max != null ? "is at most " + max : "has a value";
    }

    /** By way of its text, so a float such as 0.1 does not show its rounding error. */
    private static String number(Number value) {
        return value == null ? null : new BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
    }

    /** @return the text as a markdown code span that nothing in it can end */
    static String code(String text) {
        String line = text.replaceAll("\\R", " ");
        int longest = 0;
        int run = 0;
        for (int i = 0; i < line.length(); i++) {
            run = line.charAt(i) == '`' ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        String fence = "`".repeat(longest + 1);
        String pad = longest > 0 ? " " : "";
        return fence + pad + line + pad + fence;
    }
}
