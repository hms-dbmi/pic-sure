package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * A draft report as the model wrote it: text, and the cells whose code and outputs go in it. It never holds an output.
 *
 * @param title the report's title
 * @param sections the sections written so far, in the order a paper has them
 * @param done whether the model has said it is finished, so it may be downloaded
 * @param reproduced whether running its cells again from a clean start gave the same outputs
 */
record ReportDraft(String title, Map<Section, List<Item>> sections, boolean done, boolean reproduced) {

    enum Section {
        INTRODUCTION, METHODS, RESULTS, DISCUSSION, CONCLUSION, REFERENCES;

        /** @return the name the model uses for it */
        String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** @return its heading in the report */
        String heading() {
            return name().charAt(0) + key().substring(1);
        }
    }

    /** One entry of a section. */
    sealed interface Item {
    }

    /** @param markdown the model's words, checked by {@link ReportTools} */
    record Text(String markdown) implements Item {
    }

    /**
     * @param cellId a kept cell, whose code and outputs go in as they are
     * @param caption the caption for what it shows, or null
     */
    record Cell(String cellId, String caption) implements Item {
    }

    ReportDraft {
        EnumMap<Section, List<Item>> ordered = new EnumMap<>(Section.class);
        sections.forEach((section, items) -> ordered.put(section, List.copyOf(items)));
        sections = Collections.unmodifiableMap(ordered);
    }

    /** @return this draft with those sections written or replaced, so it is no longer finished or checked */
    ReportDraft with(String newTitle, Map<Section, List<Item>> changed) {
        EnumMap<Section, List<Item>> merged = new EnumMap<>(Section.class);
        merged.putAll(sections);
        merged.putAll(changed);
        return new ReportDraft(newTitle, merged, false, false);
    }

    /** @return this draft as finished */
    ReportDraft finished(boolean cellsReproduced) {
        return new ReportDraft(title, sections, true, cellsReproduced);
    }

    /** @return the cells in it, in the order a reader runs them */
    List<String> cellIds() {
        return sections.values().stream().flatMap(List::stream).filter(Cell.class::isInstance).map(item -> ((Cell) item).cellId()).toList();
    }
}
