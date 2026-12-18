package com.tracedb.engine;

/**
 * Immutable engine trace event emitted for visual debugging and observability.
 */
public class TraceEvent {
    private final long id;
    private final String timestamp;
    private final String type;
    private final String message;
    private final String details;

    public TraceEvent(long id, String timestamp, String type, String message, String details) {
        this.id = id;
        this.timestamp = timestamp;
        this.type = type;
        this.message = message;
        this.details = details == null ? "" : details;
    }

    public long getId() {
        return id;
    }

    public String getTimestamp() {
        return timestamp;
    }

    public String getType() {
        return type;
    }

    public String getMessage() {
        return message;
    }

    public String getDetails() {
        return details;
    }

    public String toJson() {
        return "{"
                + "\"id\":" + id + ","
                + "\"timestamp\":" + JsonUtil.quote(timestamp) + ","
                + "\"type\":" + JsonUtil.quote(type) + ","
                + "\"message\":" + JsonUtil.quote(message) + ","
                + "\"details\":" + JsonUtil.quote(details)
                + "}";
    }
}
