package com.tracedb.concurrency;

import com.tracedb.engine.JsonUtil;

/**
 * Immutable MVCC version record for a single key at a specific commit timestamp.
 */
public class VersionedValue {
    private final long version;
    private final String value;
    private final boolean deleted;
    private final long walOffset;
    private final long txId;

    public VersionedValue(long version, String value, boolean deleted, long walOffset, long txId) {
        this.version = version;
        this.value = value;
        this.deleted = deleted;
        this.walOffset = walOffset;
        this.txId = txId;
    }

    public long getVersion() {
        return version;
    }

    public String getValue() {
        return value;
    }

    public boolean isDeleted() {
        return deleted;
    }

    public long getWalOffset() {
        return walOffset;
    }

    public long getTxId() {
        return txId;
    }

    public String toJson() {
        return "{"
                + "\"version\":" + version + ","
                + "\"value\":" + JsonUtil.quote(value) + ","
                + "\"deleted\":" + deleted + ","
                + "\"walOffset\":" + walOffset + ","
                + "\"txId\":" + txId
                + "}";
    }
}
