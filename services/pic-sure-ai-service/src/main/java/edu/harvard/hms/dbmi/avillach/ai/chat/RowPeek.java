package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds code that takes the first or last rows of the data with {@code head()} or {@code tail()}, so {@code run_code} can refuse it before
 * it runs. The top of a summary, such as {@code value_counts().head(10)}, is not such code.
 *
 * <p>It follows names through one cell and does not parse Python, so it stops a habit and not a determined caller. A name the cell never
 * assigned counts as data.
 */
final class RowPeek {

    /** Attributes whose result is a summary, or a new object the code built, and no longer rows of the data. */
    private static final Set<String> SUMMARIES = Set.of(
        "value_counts", "describe", "crosstab", "pivot_table", "agg", "aggregate", "mean", "sum", "count", "median", "std", "var", "sem",
        "min", "max", "corr", "cov", "nunique", "quantile", "size", "mode", "skew", "DataFrame", "Series", "columns", "dtypes", "shape"
    );
    /** The most characters one expression is followed for, so odd code cannot make this slow. */
    private static final int MAX_EXPRESSION = 2_000;
    private static final Pattern COMMENT = Pattern.compile("(?m)(^|\\s)#.*$");
    private static final Pattern NAME = Pattern.compile("(?<![\\w.])[A-Za-z_]\\w*");
    private static final Pattern ASSIGNS = Pattern.compile("[ \\t]*=(?!=)[\\s(]*");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\s*\\.\\s*([A-Za-z_]\\w*)");
    private static final Pattern STATEMENT_END = Pattern.compile("[\\s)]*?(?:[\\n;]|\\z)");

    /** What following one expression found: whether it takes the first or last rows, whether it is still rows, and where it ends. */
    private record Expression(boolean peeks, boolean rows, int end) {
    }

    private RowPeek() {}

    static boolean in(String source) {
        String code = COMMENT.matcher(source).replaceAll("$1");
        Set<String> summaries = new HashSet<>();
        Matcher name = NAME.matcher(code);
        while (name.find()) {
            if (!summaries.contains(name.group()) && follow(code, name.end()).peeks()) {
                return true;
            }
            Matcher assigns = ASSIGNS.matcher(code).region(name.end(), code.length());
            if (startsLine(code, name.start()) && assigns.lookingAt()) {
                if (assignsRows(code, assigns.end(), summaries)) {
                    summaries.remove(name.group());
                } else {
                    // Checked before the name changes meaning, since the value can use the name's old one.
                    Matcher value = NAME.matcher(code).region(assigns.end(), code.length());
                    if (value.lookingAt() && !summaries.contains(value.group()) && follow(code, value.end()).peeks()) {
                        return true;
                    }
                    summaries.add(name.group());
                }
            }
        }
        return false;
    }

    private static boolean assignsRows(String code, int from, Set<String> summaries) {
        Matcher root = NAME.matcher(code).region(from, code.length());
        if (!root.lookingAt() || summaries.contains(root.group()) || code.startsWith("(", root.end())) {
            return false;
        }
        Expression value = follow(code, root.end());
        return value.rows() && STATEMENT_END.matcher(code).region(value.end(), code.length()).lookingAt();
    }

    private static boolean startsLine(String code, int at) {
        int i = at - 1;
        while (i >= 0 && (code.charAt(i) == ' ' || code.charAt(i) == '\t')) {
            i--;
        }
        return i < 0 || code.charAt(i) == '\n' || code.charAt(i) == ';';
    }

    /** Follows the attributes, calls and subscripts after a name. */
    private static Expression follow(String code, int from) {
        int at = from;
        boolean rows = true;
        int limit = Math.min(code.length(), from + MAX_EXPRESSION);
        while (at < limit) {
            char c = code.charAt(at);
            if (c == '(' || c == '[') {
                int close = closing(code, at, limit);
                if (close < 0) {
                    break;
                }
                at = close + 1;
                continue;
            }
            Matcher attribute = ATTRIBUTE.matcher(code).region(at, limit);
            if (!attribute.lookingAt()) {
                break;
            }
            at = attribute.end();
            String called = attribute.group(1);
            if (rows && ("head".equals(called) || "tail".equals(called)) && code.startsWith("(", at)) {
                return new Expression(true, true, at);
            }
            rows = rows && !SUMMARIES.contains(called);
        }
        return new Expression(false, rows, at);
    }

    /** @return where the bracket opened at {@code open} closes, skipping quoted text, or -1 if it does not close before {@code limit} */
    private static int closing(String code, int open, int limit) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < limit; i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if ((c == ')' || c == ']' || c == '}') && --depth == 0) {
                return i;
            }
        }
        return -1;
    }
}
