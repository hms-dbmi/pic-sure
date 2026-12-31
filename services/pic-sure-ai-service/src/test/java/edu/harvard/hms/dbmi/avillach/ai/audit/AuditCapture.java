package edu.harvard.hms.dbmi.avillach.ai.audit;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** Keeps the audit events that would have gone to the logging service. */
public final class AuditCapture {

    public final List<LoggingEvent> events = new CopyOnWriteArrayList<>();
    public final WorkbenchAudit audit;

    public AuditCapture() {
        LoggingClient client = mock(LoggingClient.class);
        doAnswer(call -> events.add(call.getArgument(0))).when(client).send(any(), any(), any());
        audit = new WorkbenchAudit(client);
    }

    public List<LoggingEvent> of(String action) {
        return events.stream().filter(event -> action.equals(event.getAction())).toList();
    }

    public List<String> actions() {
        return events.stream().map(LoggingEvent::getAction).toList();
    }

    /** Every event as the logging service would receive it. */
    public String json() {
        try {
            return new ObjectMapper().writeValueAsString(events);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
