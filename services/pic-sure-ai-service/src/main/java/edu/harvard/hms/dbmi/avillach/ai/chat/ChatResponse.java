package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * {@code POST /ai/chat}'s response body: {@code { response, query?, facets?, search? }}. Each of
 * {@code query}/{@code facets}/{@code search} is present only when this turn actually changed it -- most turns are dictionary Q&A with no
 * query involved at all, per {@code PLAN.md}'s Goal section. A part that is present replaces that part of the researcher's state whole.
 *
 * <p>{@code query} holds only the fields the assistant may set -- {@code select}, {@code phenotypicClause}, {@code genomicFilters}. The UI
 * sets those three on its own query object and keeps the rest ({@code expectedResultType}, {@code authorizationFilters}, ...).
 *
 * @param response the model's final chat reply
 * @param query the updated {@code select}/{@code phenotypicClause}/{@code genomicFilters}, or null if this turn didn't change it
 * @param facets the updated facet selection, or null if this turn didn't change it
 * @param search the updated dictionary search text, or null if this turn didn't change it
 * @param notice something about the service the researcher should be told, such as that their earlier conversation was closed for room; or
 *        null
 * @param unfinished true when the turn stopped early and "continue" carries on from it, or null
 * @param report whether a draft report can be written or downloaded, or null
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "The model's reply to a chat turn, plus any query, facet or search state the turn changed.")
public record ChatResponse(
    @Schema(
        description = "The model's final chat reply.", example = "Three studies include blood pressure measurements.",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) String response,
    @Schema(
        description = "The updated select, phenotypicClause and genomicFilters, to set on the researcher's own query object, keeping "
            + "its other fields. Absent when the turn did not change it."
    ) JsonNode query,
    @Schema(description = "The updated facet selection. Absent when the turn did not change it.") List<FacetSelection> facets,
    @Schema(
        description = "The updated dictionary search text; empty clears it. Absent when the turn did not change it.",
        example = "blood pressure"
    ) String search,
    @Schema(
        description = "Plain text for the researcher about the service itself, not the dictionary: for example that this conversation's "
            + "earlier messages were dropped to make room. Absent when there is nothing to tell.",
        example = "Your earlier messages in this conversation were cleared, so this message starts a new conversation."
    ) String notice,
    @Schema(
        description = "Workbench turns only: an opaque reference for each view (table or figure) the turn's code produced, in order, for the "
            + "browser to fetch. Never the view's content. Absent outside the workbench or when the turn showed nothing.",
        example = "[\"view-1\"]"
    ) List<String> views,
    @Schema(
        description = "Workbench turns only: one entry for each cohort the turn loaded into the analysis session, in order, with the counts "
            + "of its rows and columns. Absent outside the workbench or when the turn loaded nothing."
    ) List<CohortLoad> cohortLoads,
    @Schema(
        description = "Workbench turns only: each cell of code the turn ran, in run order, with the model's own code and how it ended. "
            + "Absent outside the workbench or when the turn ran no code."
    ) List<CellEntry> cells,
    @Schema(
        description = "Workbench turns only: the messages the assistant sent while it was still working, in the order sent. They come before "
            + "the reply. Absent outside the workbench or when it sent none."
    ) List<TurnUpdate> updates,
    @Schema(
        description = "True when the turn ran out of steps before it was finished and kept what it had, so sending \"continue\" carries on "
            + "from there. Absent otherwise.",
        example = "true"
    ) Boolean unfinished,
    @Schema(
        description = "Workbench turns only, where draft reports are switched on: \"available\" when the analysis has results a draft "
            + "report could be written from, \"ready\" when one is written and can be downloaded. Absent otherwise.",
        example = "ready"
    ) String report
) implements TurnAnswer {

    public ChatResponse(
        String response, JsonNode query, List<FacetSelection> facets, String search, String notice, List<String> views,
        List<CohortLoad> cohortLoads
    ) {
        this(response, query, facets, search, notice, views, cohortLoads, null, null, null, null);
    }

    public ChatResponse(String response, JsonNode query, List<FacetSelection> facets, String search, String notice, List<String> views) {
        this(response, query, facets, search, notice, views, null);
    }

    public ChatResponse(String response, JsonNode query, List<FacetSelection> facets, String search, String notice) {
        this(response, query, facets, search, notice, null, null);
    }

    public ChatResponse(String response, JsonNode query, List<FacetSelection> facets, String search) {
        this(response, query, facets, search, null, null, null);
    }

    /** @return this response carrying the notice */
    public ChatResponse withNotice(String notice) {
        return new ChatResponse(response, query, facets, search, notice, views, cohortLoads, cells, updates, unfinished, report);
    }

    /** @return this response carrying the view references; an empty list is left out */
    public ChatResponse withViews(List<String> views) {
        return new ChatResponse(
            response, query, facets, search, notice, views == null || views.isEmpty() ? null : List.copyOf(views), cohortLoads, cells,
            updates, unfinished, report
        );
    }

    /** @return this response carrying the cohorts the turn loaded; an empty list is left out */
    public ChatResponse withCohortLoads(List<CohortLoad> cohortLoads) {
        return new ChatResponse(
            response, query, facets, search, notice, views, cohortLoads == null || cohortLoads.isEmpty() ? null : List.copyOf(cohortLoads),
            cells, updates, unfinished, report
        );
    }

    /** @return this response carrying the cells the turn ran; an empty list is left out */
    public ChatResponse withCells(List<CellEntry> cells) {
        return new ChatResponse(
            response, query, facets, search, notice, views, cohortLoads, cells == null || cells.isEmpty() ? null : List.copyOf(cells),
            updates, unfinished, report
        );
    }

    /** @return this response carrying the messages sent during the turn; an empty list is left out */
    public ChatResponse withUpdates(List<TurnUpdate> updates) {
        return new ChatResponse(
            response, query, facets, search, notice, views, cohortLoads, cells,
            updates == null || updates.isEmpty() ? null : List.copyOf(updates), unfinished, report
        );
    }

    /** @return this response marked as one "continue" carries on from; false is left out */
    public ChatResponse withUnfinished(boolean unfinished) {
        return new ChatResponse(
            response, query, facets, search, notice, views, cohortLoads, cells, updates, unfinished ? true : null, report
        );
    }

    /** @return this response saying whether a draft report can be written or downloaded; null is left out */
    public ChatResponse withReport(String report) {
        return new ChatResponse(response, query, facets, search, notice, views, cohortLoads, cells, updates, unfinished, report);
    }

    /**
     * A reply with no query/facets/search change -- the common case (prose-only dictionary Q&A).
     *
     * @param response the model's final chat reply
     * @return the response with every optional field null
     */
    public static ChatResponse textOnly(String response) {
        return new ChatResponse(response, null, null, null);
    }
}
