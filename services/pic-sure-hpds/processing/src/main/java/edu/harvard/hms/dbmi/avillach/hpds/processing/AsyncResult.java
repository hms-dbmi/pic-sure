package edu.harvard.hms.dbmi.avillach.hpds.processing;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import edu.harvard.dbmi.avillach.domain.PicSureStatus;
import edu.harvard.dbmi.avillach.logging.LoggingClient;
import edu.harvard.dbmi.avillach.logging.LoggingEvent;
import edu.harvard.hms.dbmi.avillach.hpds.processing.io.ResultWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;

import edu.harvard.hms.dbmi.avillach.hpds.data.query.Query;
import org.springframework.http.MediaType;

public class AsyncResult implements Runnable, Comparable<AsyncResult> {

    private static Logger log = LoggerFactory.getLogger(AsyncResult.class);

    public byte[] readAllBytes() {
        try {
            return stream.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void closeWriter() {
        stream.closeWriter();
    }

    private MediaType responseType;

    public MediaType getResponseType() {
        return responseType;
    }

    public File getFile() {
        return stream.getFile();
    }

    public static enum Status {
        SUCCESS {
            @Override
            public PicSureStatus toPicSureStatus() {
                return PicSureStatus.AVAILABLE;
            }
        },
        ERROR {
            @Override
            public PicSureStatus toPicSureStatus() {
                return PicSureStatus.ERROR;
            }
        },
        PENDING {
            @Override
            public PicSureStatus toPicSureStatus() {
                return PicSureStatus.QUEUED;
            }
        },
        RUNNING {
            @Override
            public PicSureStatus toPicSureStatus() {
                return PicSureStatus.PENDING;
            }
        },
        RETRY {
            @Override
            public PicSureStatus toPicSureStatus() {
                return PicSureStatus.QUEUED;
            }
        };

        public abstract PicSureStatus toPicSureStatus();
    }

    private Query query;

    public Query getQuery() {
        return query;
    }

    private Status status;

    public Status getStatus() {
        return status;
    }

    public AsyncResult setStatus(Status status) {
        this.status = status;
        return this;
    }

    private long queuedTime;

    public long getQueuedTime() {
        return queuedTime;
    }

    public AsyncResult setQueuedTime(long queuedTime) {
        this.queuedTime = queuedTime;
        return this;
    }

    private long completedTime;

    public long getCompletedTime() {
        return completedTime;
    }

    private int retryCount;

    private int queueDepth;

    public int getQueueDepth() {
        return queueDepth;
    }

    public AsyncResult setQueueDepth(int queueDepth) {
        this.queueDepth = queueDepth;
        return this;
    }

    private int positionInQueue;

    public AsyncResult setPositionInQueue(int positionInQueue) {
        this.positionInQueue = positionInQueue;
        return this;
    }

    private int numRows;

    private int numColumns;

    private String id;

    public String getId() {
        return id;
    }

    public AsyncResult setId(String id) {
        this.id = id;
        return this;
    }

    @JsonIgnore
    private ResultStoreStream stream;

    public ResultStoreStream getStream() {
        return stream;
    }

    @JsonIgnore
    private String[] headerRow;

    /*
     * The result needs access to the jobQueue so it can requeue itself if it fails due to insufficient available heap to build its result
     * array.
     * 
     * The actual exception is thrown in @see ResultStore#constructor
     */
    @JsonIgnore
    private ExecutorService jobQueue;

    public ExecutorService getJobQueue() {
        return jobQueue;
    }

    public AsyncResult setJobQueue(ExecutorService jobQueue) {
        this.jobQueue = jobQueue;
        return this;
    }

    @JsonIgnore
    private LoggingClient loggingClient;

    public AsyncResult setLoggingClient(LoggingClient loggingClient) {
        this.loggingClient = loggingClient;
        return this;
    }

    @JsonIgnore
    private HpdsProcessor processor;

    public HpdsProcessor getProcessor() {
        return processor;
    }

    public AsyncResult(Query query, HpdsProcessor processor, ResultWriter writer) {
        this.query = query;
        this.processor = processor;
        this.headerRow = processor.getHeaderRow(query);
        this.responseType = writer.getResponseType();
        try {
            stream = new ResultStoreStream(headerRow, writer);
        } catch (IOException e) {
            log.error("Exception creating result stream", e);
        }
    }

    public void appendResults(List<String[]> dataEntries) {
        stream.appendResults(dataEntries);
    }

    public void appendMultiValueResults(List<List<List<String>>> dataEntries) {
        stream.appendMultiValueResults(dataEntries);
    }

    public void appendResultStore(ResultStore resultStore) {
        stream.appendResultStore(resultStore);
    }


    private void sendEvent(String eventType, String action, Map<String, String> metadata) {
        if (loggingClient != null && loggingClient.isEnabled()) {
            try {
                loggingClient.send(LoggingEvent.builder(eventType).action(action).metadata(Map.copyOf(metadata)).build());
            } catch (Exception e) {
                log.warn("Failed to send audit log event", e);
            }
        }
    }

    @Override
    public void run() {
        status = AsyncResult.Status.RUNNING;
        long startTime = System.currentTimeMillis();

        sendEvent(
            "QUERY", "query.execution.started",
            Map.of("query_id", id != null ? id : "unknown", "result_type", String.valueOf(query.getExpectedResultType()))
        );

        try {
            stream.prepareWriter();
            processor.runQuery(query, this);
            this.numColumns = this.headerRow.length;
            this.numRows = stream.getNumRows();
            long durationMs = System.currentTimeMillis() - startTime;
            log.info("Ran Query in " + durationMs + "ms for " + numRows + " rows and " + numColumns + " columns");
            this.status = AsyncResult.Status.SUCCESS;

            sendEvent(
                "QUERY", "query.completed",
                Map.of(
                    "query_id", id != null ? id : "unknown", "result_type", String.valueOf(query.getExpectedResultType()), "status",
                    "success", "duration_ms", String.valueOf(durationMs), "row_count", String.valueOf(numRows)
                )
            );
        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - startTime;
            log.error("Query failed in " + durationMs + "ms", e);
            this.status = AsyncResult.Status.ERROR;

            sendEvent(
                "QUERY", "query.completed",
                Map.of(
                    "query_id", id != null ? id : "unknown", "result_type", String.valueOf(query.getExpectedResultType()), "status",
                    "error", "duration_ms", String.valueOf(durationMs)
                )
            );
        } finally {
            this.completedTime = System.currentTimeMillis();
        }
    }

    public void enqueue() {
        try {
            this.jobQueue.execute(this);
        } catch (RejectedExecutionException e) {
            this.status = AsyncResult.Status.ERROR;
        }
    }

    public void open() {
        stream.open();
    }

    @Override
    public int compareTo(AsyncResult o) {
        return this.query.getId().compareTo(o.query.getId());
    }

    public Path getTempFilePath() {
        return stream.getTempFilePath();
    }

}
