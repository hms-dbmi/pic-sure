package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;

/** One entry of a saved notebook layout: a kept cell, verbatim, or markdown the model wrote. */
public sealed interface NotebookItem {

    /** @param cellId a kept cell, whose code goes in verbatim */
    record CellRef(String cellId) implements NotebookItem {
    }

    /** @param text headings and explanation, never code */
    record Markdown(String text) implements NotebookItem {
    }

    /** @return every kept cell, in the order given, with no markdown: what a download holds when the model chose no layout */
    static List<NotebookItem> defaultLayout(List<LoggedCell> kept) {
        return kept.stream().<NotebookItem>map(cell -> new CellRef(cell.cellId())).toList();
    }
}
