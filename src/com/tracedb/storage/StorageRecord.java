package com.tracedb.storage;

import com.tracedb.engine.JsonUtil;

/**
 * Represents a single durable record persisted inside the Write-Ahead Log (WAL).
 */
public class StorageRecord {
    private final long offset;
    private final String operation;
    private final long txId;
    private final long version;
    private final String key;
    private final String value;
    private final long crc32;

    public StorageRecord(long offset, String operation, long txId, long version,
                         String key, String value, long crc32) {
        this.offset = offset;
        this.operation = operation;
        this.txId = txId;
        this.version = version;
        this.key = key;
        this.value = value;
        this.crc32 = crc32;
    }

    public long getOffset() {
        return offset;
    }

    public String getOperation() {
        return operation;
    }

    public long getTxId() {
        return txId;
    }

    public long getVersion() {
        return version;
    }

    public String getKey() {
        return key;
    }

    public String getValue() {
        return value;
    }

    public long getCrc32() {
        return crc32;
    }

    public String toJson() {
        return "{"
                + "\"offset\":" + offset + ","
                + "\"operation\":" + JsonUtil.quote(operation) + ","
                + "\"txId\":" + txId + ","
                + "\"version\":" + version + ","
                + "\"key\":" + JsonUtil.quote(key) + ","
                + "\"value\":" + JsonUtil.quote(value) + ","
                + "\"crc32\":" + JsonUtil.quote(String.format("%08x", crc32))
                + "}";
    }
}
