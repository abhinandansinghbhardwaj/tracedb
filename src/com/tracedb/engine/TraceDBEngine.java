package com.tracedb.engine;

import com.tracedb.concurrency.Transaction;
import com.tracedb.concurrency.TransactionManager;
import com.tracedb.index.BTreeIndex;
import com.tracedb.storage.StorageRecord;
import com.tracedb.storage.WriteAheadLog;

import java.io.IOException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * High-level facade for the TraceDB Storage Engine.
 * Combines:
 *   1. Append-only Write-Ahead Log (WAL) with CRC32 checksums & fsync() durability
 *   2. Custom balanced B-Tree index (key -> exact WAL byte offset)
 *   3. ACID Transactions with MVCC Snapshot Isolation & DFS Deadlock Detection
 *   4. Structured TraceLogger for real-time visual debugging
 */
public class TraceDBEngine {

    private final WriteAheadLog wal;
    private final TraceLogger traceLogger;
    private final BTreeIndex btree;
    private final TransactionManager txManager;

    public TraceDBEngine(String walPath) throws IOException {
        this(walPath, 3, true);
    }

    public TraceDBEngine(String walPath, int btreeMinDegree, boolean syncOnWrite) throws IOException {
        this.wal = new WriteAheadLog(walPath, syncOnWrite);
        this.traceLogger = new TraceLogger(150);
        this.btree = new BTreeIndex(btreeMinDegree, traceLogger);
        this.txManager = new TransactionManager(wal, btree, traceLogger);
        recover();
    }

    private void recover() throws IOException {
        List<StorageRecord> records = wal.readAll();
        boolean prevEnabled = true;
        traceLogger.setEnabled(false);
        for (StorageRecord rec : records) {
            txManager.applyRecoveredRecord(rec);
        }
        traceLogger.setEnabled(prevEnabled);

        int corrupted = wal.getCorruptedRecordCount();
        String details = "Active keys=" + btree.size()
                + " | B-Tree height=" + btree.height()
                + (corrupted > 0 ? " | Skipped corrupted records=" + corrupted : " | CRC32 verified");
        traceLogger.log(
                "RECOVERY_COMPLETE",
                "Replayed " + records.size() + " WAL record(s) from " + wal.getFilePath(),
                details
        );
    }

    public WriteAheadLog getWal() {
        return wal;
    }

    public BTreeIndex getBTree() {
        return btree;
    }

    public TransactionManager getTransactionManager() {
        return txManager;
    }

    public TraceLogger getTraceLogger() {
        return traceLogger;
    }

    // --- Auto-commit key-value operations ---

    public synchronized long set(String key, String value) throws IOException {
        validateKey(key);
        return txManager.autoSet(key, value == null ? "" : value);
    }

    /**
     * Indexed O(log N) lookup via B-Tree -> O(1) disk seek directly to the WAL byte offset.
     */
    public synchronized String get(String key) throws IOException {
        validateKey(key);
        Long offset = btree.get(key);
        if (offset == null) {
            return null;
        }
        StorageRecord rec = wal.readAtOffset(offset);
        if (rec == null || !"SET".equals(rec.getOperation())) {
            return null;
        }
        return rec.getValue();
    }

    public synchronized boolean delete(String key) throws IOException {
        validateKey(key);
        return txManager.autoDelete(key);
    }

    /**
     * Lexicographical range scan powered directly by the B-Tree index.
     */
    public synchronized List<Map.Entry<String, String>> range(String startKey, String endKey) throws IOException {
        List<Map.Entry<String, Long>> indexed = btree.rangeQuery(startKey, endKey);
        List<Map.Entry<String, String>> results = new ArrayList<>(indexed.size());
        for (Map.Entry<String, Long> entry : indexed) {
            StorageRecord rec = wal.readAtOffset(entry.getValue());
            if (rec != null && "SET".equals(rec.getOperation())) {
                results.add(new AbstractMap.SimpleEntry<>(entry.getKey(), rec.getValue()));
            }
        }
        return results;
    }

    // --- Explicit ACID Transaction operations ---

    public synchronized Transaction beginTransaction() {
        return txManager.begin();
    }

    public synchronized TransactionManager.OpResult txSet(long txId, String key, String value) {
        validateKey(key);
        return txManager.txSet(txId, key, value == null ? "" : value);
    }

    public synchronized TransactionManager.OpResult txGet(long txId, String key) {
        validateKey(key);
        return txManager.txGet(txId, key);
    }

    public synchronized TransactionManager.OpResult txDelete(long txId, String key) {
        validateKey(key);
        return txManager.txDelete(txId, key);
    }

    public synchronized TransactionManager.OpResult commitTransaction(long txId) throws IOException {
        return txManager.commit(txId);
    }

    public synchronized TransactionManager.OpResult rollbackTransaction(long txId) {
        return txManager.rollback(txId);
    }

    // --- Maintenance & Demo Helpers ---

    /**
     * Rewrites the WAL keeping only live keys, shrinking disk usage and updating B-Tree offsets.
     */
    public synchronized long compact() throws IOException {
        Map<String, String> live = txManager.getLiveEntriesMap();
        Map<String, Long> newOffsets = new LinkedHashMap<>();
        long reclaimed = wal.compact(live, txManager.getGlobalVersion(), newOffsets);
        txManager.updateOffsetsAfterCompaction(newOffsets);
        traceLogger.log(
                "WAL_COMPACT",
                "Compacted WAL -> reclaimed " + reclaimed + " bytes",
                "Retained " + live.size() + " live key(s); rebuilt B-Tree offsets"
        );
        return reclaimed;
    }

    public synchronized void seedDemoData() throws IOException {
        String[][] samples = {
                {"account:alice", "1000"},
                {"account:bob", "2500"},
                {"config:mode", "production"},
                {"order:101", "shipped"},
                {"order:102", "pending"},
                {"product:gpu", "RTX-5080"},
                {"user:abhinandan", "backend-dev"},
                {"user:rahul", "systems-eng"}
        };
        for (String[] pair : samples) {
            set(pair[0], pair[1]);
        }
    }

    public synchronized void reset() throws IOException {
        wal.reset();
        btree.clear();
        txManager.reset();
        traceLogger.clear();
        traceLogger.log("ENGINE_RESET", "Database and WAL cleared", "Fresh empty state ready");
    }

    /**
     * Exports the full live engine state (stats, B-Tree hierarchy, entries, transactions,
     * locks, wait-for graph, trace stream, and recent WAL records) as a JSON payload.
     */
    public synchronized String getStateJson() throws IOException {
        List<StorageRecord> allWal = wal.readAll();
        int walTotal = allWal.size();
        int start = Math.max(0, walTotal - 25);

        StringBuilder walJson = new StringBuilder("[");
        for (int i = walTotal - 1; i >= start; i--) {
            if (i < walTotal - 1) walJson.append(",");
            walJson.append(allWal.get(i).toJson());
        }
        walJson.append("]");

        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"stats\":{");
        sb.append("\"activeKeys\":").append(btree.size()).append(",");
        sb.append("\"walSizeBytes\":").append(wal.getFileSizeBytes()).append(",");
        sb.append("\"walRecords\":").append(walTotal).append(",");
        sb.append("\"corruptedRecords\":").append(wal.getCorruptedRecordCount()).append(",");
        sb.append("\"btreeMinDegree\":").append(btree.getMinDegree()).append(",");
        sb.append("\"btreeHeight\":").append(btree.height()).append(",");
        sb.append("\"btreeNodes\":").append(btree.nodeCount()).append(",");
        sb.append("\"btreeSplits\":").append(btree.getSplitCount()).append(",");
        sb.append("\"globalVersion\":").append(txManager.getGlobalVersion());
        sb.append("},");
        sb.append("\"btree\":").append(btree.toJson()).append(",");
        sb.append("\"entries\":").append(txManager.liveEntriesToJson()).append(",");
        sb.append("\"transactions\":").append(txManager.transactionsToJson()).append(",");
        sb.append("\"locks\":").append(txManager.locksToJson()).append(",");
        sb.append("\"waitForGraph\":").append(txManager.getDeadlockDetector().toJson()).append(",");
        sb.append("\"traces\":").append(traceLogger.toJson(60)).append(",");
        sb.append("\"walPreview\":").append(walJson);
        sb.append("}");
        return sb.toString();
    }

    private static void validateKey(String key) {
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalArgumentException("Key must not be empty.");
        }
    }
}
