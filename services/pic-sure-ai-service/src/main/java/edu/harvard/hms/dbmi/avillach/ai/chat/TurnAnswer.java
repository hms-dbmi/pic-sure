package edu.harvard.hms.dbmi.avillach.ai.chat;

import io.swagger.v3.oas.annotations.media.Schema;

/** What fetching a workbench turn answers: the reply, or while the turn still runs, what it has done so far. */
@Schema(description = "The reply to a message, or what its turn has done so far while it is still running.")
public sealed interface TurnAnswer permits ChatResponse, TurnProgress.View {
}
