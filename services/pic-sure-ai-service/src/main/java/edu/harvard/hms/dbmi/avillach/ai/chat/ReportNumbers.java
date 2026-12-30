package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import edu.harvard.hms.dbmi.avillach.ai.chat.ReportDraft.Section;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutput;

/**
 * Finds decimals in a report's results text that none of its results show, such as a mean the model filled in from nowhere. It is a prompt
 * to look, not proof of a mistake: a figure worked out from others, such as a percentage of two counts, is found too.
 */
final class ReportNumbers {

    /** A decimal in the text. One after a less-than sign is a threshold, such as {@code p < 0.05}, and is skipped. */
    private static final Pattern WRITTEN = Pattern.compile("([<\\u2264]\\s?)?(?<![\\d.,])(\\d[\\d,]*\\.\\d+)(?![\\d.])");
    private static final Pattern SHOWN = Pattern.compile("\\d[\\d,]*(?:\\.\\d+)?(?:[eE][-+]?\\d{1,3})?");
    private static final double ROUNDING_SLACK = 1e-9;

    private ReportNumbers() {}

    /**
     * @param written the text to check
     * @param shown the results, as text
     * @return each decimal in the text that no result rounds to, as itself or as a percentage, once and in order
     */
    static List<String> notShown(List<String> written, List<String> shown) {
        double[] values =
            shown.stream().flatMap(text -> SHOWN.matcher(text).results()).mapToDouble(match -> value(match.group())).toArray();
        Set<String> missing = new LinkedHashSet<>();
        for (String text : written) {
            Matcher number = WRITTEN.matcher(text);
            while (number.find()) {
                if (number.group(1) == null && !isShown(number.group(2), values)) {
                    missing.add(number.group(2));
                }
            }
        }
        return List.copyOf(missing);
    }

    /** @return the text and captions of the results section */
    static List<String> resultsText(ReportDraft draft) {
        List<String> texts = new ArrayList<>();
        for (ReportDraft.Item item : draft.sections().getOrDefault(Section.RESULTS, List.of())) {
            switch (item) {
                case ReportDraft.Text text -> texts.add(text.markdown());
                case ReportDraft.Cell cell -> {
                    if (cell.caption() != null) {
                        texts.add(cell.caption());
                    }
                }
            }
        }
        return texts;
    }

    /** @return the numbers' source for one output, or an empty string for one that shows none */
    static String shownIn(CellOutput.Item item) {
        return switch (item) {
            case CellOutput.TextItem text -> text.text();
            case CellOutput.TableItem table -> table.rows().toString();
            case CellOutput.FigureItem figure -> "";
            case CellOutput.WithheldItem withheld -> "";
            case CellOutput.ErrorItem error -> "";
        };
    }

    private static boolean isShown(String written, double[] values) {
        double wanted = value(written);
        double half = 0.5 * Math.pow(10, -(written.length() - written.indexOf('.') - 1)) + ROUNDING_SLACK;
        for (double value : values) {
            if (Math.abs(value - wanted) <= half || Math.abs(value * 100 - wanted) <= half) {
                return true;
            }
        }
        return false;
    }

    private static double value(String number) {
        return Double.parseDouble(number.replace(",", ""));
    }
}
