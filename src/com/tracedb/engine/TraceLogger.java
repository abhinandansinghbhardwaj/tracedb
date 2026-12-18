package com.tracedb.engine;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe ring buffer that captures internal database engine operations
 * (WAL appends, B-Tree splits, MVCC snapshot reads, lock waits, and deadlocks).
 */
public class TraceLogger {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final int maxEvents;
    private final Deque<TraceEvent> events;
    private final AtomicLong idCounter;
    private boolean enabled;

    public TraceLogger(int maxEvents) {
        this.maxEvents = maxEvents;
        this.events = new ArrayDeque<>(maxEvents);
        this.idCounter = new AtomicLong(1);
        this.enabled = true;
    }

    public synchronized void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public synchronized void log(String type, String message, String details) {
        if (!enabled) {
            return;
        }
        String ts = LocalTime.now().format(TIME_FMT);
        TraceEvent event = new TraceEvent(idCounter.getAndIncrement(), ts, type, message, details);
        if (events.size() >= maxEvents) {
            events.removeFirst();
        }
        events.addLast(event);
    }

    public synchronized List<TraceEvent> getRecent(int limit) {
        List<TraceEvent> all = new ArrayList<>(events);
        int size = all.size();
        int from = Math.max(0, size - limit);
        List<TraceEvent> result = new ArrayList<>(size - from);
        for (int i = size - 1; i >= from; i--) {
            result.add(all.get(i));
        }
        return result;
    }

    public synchronized void clear() {
        events.clear();
    }

    public synchronized String toJson(int limit) {
        List<TraceEvent> recent = getRecent(limit);
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < recent.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(recent.get(i).toJson());
        }
        sb.append("]");
        return sb.toString();
    }
}
