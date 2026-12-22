package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;

import io.swagger.v3.oas.annotations.media.DiscriminatorMapping;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * What one cell produced, as the browser fetches it. Built only by {@link ViewRenderer}, which decides what may be in it.
 *
 * @param items one item per piece of output, in the order the cell produced it
 */
@Schema(description = "What one workbench cell produced.")
public record CellOutput(
    @Schema(description = "One item per piece of output, in the order the cell produced it. Empty when there was none.") List<Item> items
) {

    /** One piece of output. {@code kind} tells the kinds apart; every string in one is plain text, never markup. */
    @Schema(
        description = "One piece of a cell's output, told apart by kind. Every string is plain text, never markup.",
        discriminatorProperty = "kind",
        discriminatorMapping = {@DiscriminatorMapping(value = "text", schema = TextItem.class),
            @DiscriminatorMapping(value = "table", schema = TableItem.class),
            @DiscriminatorMapping(value = "figure", schema = FigureItem.class),
            @DiscriminatorMapping(value = "error", schema = ErrorItem.class),
            @DiscriminatorMapping(value = "withheld", schema = WithheldItem.class)}
    )
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        {@JsonSubTypes.Type(value = TextItem.class, name = "text"), @JsonSubTypes.Type(value = TableItem.class, name = "table"),
            @JsonSubTypes.Type(value = FigureItem.class, name = "figure"), @JsonSubTypes.Type(value = ErrorItem.class, name = "error"),
            @JsonSubTypes.Type(value = WithheldItem.class, name = "withheld")}
    )
    public sealed interface Item permits TextItem, TableItem, FigureItem, ErrorItem, WithheldItem {
    }

    /**
     * Text.
     *
     * @param stream {@code stdout} or {@code stderr} for printed output, or null for a result
     * @param text the text
     * @param truncated true when the text was cut, otherwise null
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "Printed output, or a result shown as text.")
    public record TextItem(
        @Schema(description = "stdout or stderr for printed output. Absent for a result.", example = "stdout") String stream,
        @Schema(description = "The text. Ends in a \"... truncated\" line when it was cut.", example = "mean age: 44.2") String text,
        @Schema(description = "true when the text was cut. Absent otherwise.") Boolean truncated
    ) implements Item {
    }

    /**
     * A table.
     *
     * @param columns the columns, in order
     * @param rows the rows shown, each with one string, number, boolean or null per column
     * @param totalRows how many rows the table has, shown or not
     * @param truncated whether rows were left out
     */
    @Schema(description = "A table, cut at the row limit.")
    public record TableItem(
        @Schema(description = "The columns, in order.") List<TableColumn> columns,
        @Schema(description = "The rows shown, each with one string, number, boolean or null per column.") List<List<JsonNode>> rows,
        @Schema(description = "How many rows the table has, shown or not.", example = "120") long totalRows,
        @Schema(description = "Whether rows were left out.") boolean truncated
    ) implements Item {
    }

    /**
     * One column of a table.
     *
     * @param name the column's name
     * @param dtype its pandas dtype
     */
    @Schema(description = "One column of a table.")
    public record TableColumn(
        @Schema(description = "The column's name.", example = "age") String name,
        @Schema(description = "The column's pandas dtype.", example = "int64") String dtype
    ) {
    }

    /**
     * A figure.
     *
     * @param png the PNG, base64
     * @param alt the figure's title and axis labels, or null when it has none
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "A figure.")
    public record FigureItem(
        @Schema(description = "The image: a PNG, base64-encoded.", example = "iVBORw0KGgo=") String png,
        @Schema(description = "The figure's title and axis labels. Absent when it has none.", example = "Ages; age; count") String alt
    ) implements Item {
    }

    /**
     * An error the cell raised.
     *
     * @param ename the error's type
     * @param evalue the error's message
     * @param traceback the traceback's lines
     * @param truncated true when any of the three was cut, otherwise null
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "An error the cell raised.")
    public record ErrorItem(
        @Schema(description = "The error's type.", example = "KeyError") String ename,
        @Schema(description = "The error's message.", example = "'bmi'") String evalue,
        @Schema(description = "The traceback's lines.", example = "[\"KeyError: 'bmi'\"]") List<String> traceback,
        @Schema(description = "true when the name, message or traceback was cut. Absent otherwise.") Boolean truncated
    ) implements Item {
    }

    /**
     * Output that is not shown. Never carries any of the content.
     *
     * @param type the type the sandbox gave the output
     * @param reason why it is not shown
     */
    @Schema(description = "Output that is not shown, such as HTML or a widget. Carries none of the content.")
    public record WithheldItem(
        @Schema(description = "The type the sandbox gave the output.", example = "text/html") String type,
        @Schema(description = "Why it is not shown.", example = "This kind of output cannot be shown safely.") String reason
    ) implements Item {
    }
}
