package com.tracedb.concurrency;

import com.tracedb.engine.JsonUtil;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Represents a single ACID database transaction with an MVCC snapshot timestamp,
 * local write buffer, held exclusive locks, and status lifecycle.
 */
public class Transaction {

    public enum Status {
        ACTIVE,
        COMMITTED,
        ABORTED
    }

    private final long txId;
    private final long readSnapshotTs;
    private Status status;
    private final Map<String, String> writeBuffer;
    private final Set<String> deletedKeys;
    private final Set<String> heldLocks;
    private String waitingOnKey;
    private Long waitingOnTxId;
    private String abortReason;

    public Transaction(long txId, long readSnapshotTs) {
        this.txId = txId;
        this.readSnapshotTs = readSnapshotTs;
        this.status = Status.ACTIVE;
        this.writeBuffer = new LinkedHashMap<>();
        this.deletedKeys = new LinkedHashSet<>();
        this.heldLocks = new LinkedHashSet<>();
        this.waitingOnKey = null;
        this.waitingOnTxId = null;
        this.abortReason = null;
    }

    public long getTxId() {
        return txId;
    }

    public long getReadSnapshotTs() {
        return readSnapshotTs;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public Map<String, String> getWriteBuffer() {
        return writeBuffer;
    }

    public Set<String> getDeletedKeys() {
        return deletedKeys;
    }

    public Set<String> getHeldLocks() {
        return heldLocks;
    }

    public Set<String> getHeldLocksView() {
        return Collections.unmodifiableSet(heldLocks);
    }

    public String getWaitingOnKey() {
        return waitingOnKey;
    }

    public void setWaitingOnKey(String waitingOnKey) {
        this.waitingOnKey = waitingOnKey;
    }

    public Long getWaitingOnTxId() {
        return waitingOnTxId;
    }

    public void setWaitingOnTxId(Long waitingOnTxId) {
        this.waitingOnTxId = waitingOnTxId;
    }

    public String getAbortReason() {
        return abortReason;
    }

    public void setAbortReason(String abortReason) {
        this.abortReason = abortReason;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"txId\":").append(txId).append(",");
        sb.append("\"readSnapshotTs\":").append(readSnapshotTs).append(",");
        sb.append("\"status\":").append(JsonUtil.quote(status.name())).append(",");
        sb.append("\"waitingOnKey\":").append(JsonUtil.quote(waitingOnKey)).append(",");
        sb.append("\"waitingOnTxId\":").append(waitingOnTxId == null ? "null" : waitingOnTxId).append(",");
        sb.append("\"abortReason\":").append(JsonUtil.quote(abortReason)).append(",");

        sb.append("\"heldLocks\":[");
        int i = 0;
        for (String lock : heldLocks) {
            if (i++ > 0) sb.append(",");
            sb.append(JsonUtil.quote(lock));
        }
        sb.append("],");

        sb.append("\"pendingWrites\":{");
        i = 0;
        for (Map.Entry<String, String> e : writeBuffer.entrySet()) {
            if (i++ > 0) sb.append(",");
            sb.append(JsonUtil.quote(e.getKey())).append(":").append(JsonUtil.quote(e.getValue()));
        }
        for (String delKey : deletedKeys) {
            if (i++ > 0) sb.append(",");
            sb.append(JsonUtil.quote(delKey)).append(":").append(JsonUtil.quote("(DELETE)"));
        }
        sb.append("}}");
        return sb.toString();
    }
}
