package com.tracedb.concurrency;

import com.tracedb.engine.JsonUtil;
import com.tracedb.engine.TraceLogger;
import com.tracedb.index.BTreeIndex;
import com.tracedb.storage.StorageRecord;
import com.tracedb.storage.WriteAheadLog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates ACID Transactions, Multi-Version Concurrency Control (MVCC) Snapshot Isolation,
 * exclusive row-level write locks, and DFS-based Deadlock Detection.
 */
public class TransactionManager {

    public static final class OpResult {
        private final boolean success;
        private final String status;
        private final String message;
        private final String value;
        private final long versionRead;
        private final List<Long> deadlockCycle;

        public OpResult(boolean success, String status, String message,
                        String value, long versionRead, List<Long> deadlockCycle) {
            this.success = success;
            this.status = status;
            this.message = message;
            this.value = value;
            this.versionRead = versionRead;
            this.deadlockCycle = deadlockCycle == null ? Collections.emptyList() : deadlockCycle;
        }

        public boolean isSuccess() { return success; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getValue() { return value; }
        public long getVersionRead() { return versionRead; }
        public List<Long> getDeadlockCycle() { return deadlockCycle; }

        public String toJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            sb.append("\"success\":").append(success).append(",");
            sb.append("\"status\":").append(JsonUtil.quote(status)).append(",");
            sb.append("\"message\":").append(JsonUtil.quote(message)).append(",");
            sb.append("\"value\":").append(JsonUtil.quote(value)).append(",");
            sb.append("\"versionRead\":").append(versionRead).append(",");
            sb.append("\"deadlockCycle\":[");
            for (int i = 0; i < deadlockCycle.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(deadlockCycle.get(i));
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    private final WriteAheadLog wal;
    private final BTreeIndex btree;
    private final TraceLogger logger;
    private final DeadlockDetector deadlockDetector;

    private final AtomicLong txIdGen = new AtomicLong(1);
    private final AtomicLong globalVersion = new AtomicLong(0);

    // Key -> chronological list of committed MVCC versions
    private final Map<String, List<VersionedValue>> versionStore = new LinkedHashMap<>();
    // Key -> txId currently holding exclusive write lock
    private final Map<String, Long> exclusiveLocks = new LinkedHashMap<>();
    // txId -> Transaction object (active + recent history)
    private final Map<Long, Transaction> transactions = new LinkedHashMap<>();

    public TransactionManager(WriteAheadLog wal, BTreeIndex btree, TraceLogger logger) {
        this.wal = wal;
        this.btree = btree;
        this.logger = logger;
        this.deadlockDetector = new DeadlockDetector();
    }

    public synchronized long getGlobalVersion() {
        return globalVersion.get();
    }

    public synchronized DeadlockDetector getDeadlockDetector() {
        return deadlockDetector;
    }

    /**
     * Replays a single recovered WAL record directly into MVCC version history and B-Tree.
     */
    public synchronized void applyRecoveredRecord(StorageRecord record) {
        if (record.getVersion() > globalVersion.get()) {
            globalVersion.set(record.getVersion());
        }
        if (record.getTxId() >= txIdGen.get()) {
            txIdGen.set(record.getTxId() + 1);
        }

        if ("SET".equals(record.getOperation())) {
            VersionedValue vv = new VersionedValue(
                    record.getVersion(), record.getValue(), false, record.getOffset(), record.getTxId()
            );
            versionStore.computeIfAbsent(record.getKey(), k -> new ArrayList<>()).add(vv);
            btree.put(record.getKey(), record.getOffset());
        } else if ("DEL".equals(record.getOperation())) {
            VersionedValue vv = new VersionedValue(
                    record.getVersion(), null, true, record.getOffset(), record.getTxId()
            );
            versionStore.computeIfAbsent(record.getKey(), k -> new ArrayList<>()).add(vv);
            btree.remove(record.getKey());
        }
    }

    public synchronized Transaction begin() {
        long txId = txIdGen.getAndIncrement();
        long snapshotTs = globalVersion.get();
        Transaction tx = new Transaction(txId, snapshotTs);
        transactions.put(txId, tx);
        trimTransactionHistory();
        logger.log(
                "TX_BEGIN",
                "Started TX-" + txId + " with MVCC snapshot @ v" + snapshotTs,
                "Reads will see committed versions <= v" + snapshotTs + " without blocking writers"
        );
        return tx;
    }

    public synchronized Transaction getTransaction(long txId) {
        return transactions.get(txId);
    }

    /**
     * MVCC Snapshot Read:
     *  1. Returns uncommitted writes made by this transaction itself (read-your-own-writes).
     *  2. Otherwise scans committed versions <= tx.readSnapshotTs without acquiring any lock.
     */
    public synchronized OpResult txGet(long txId, String key) {
        Transaction tx = transactions.get(txId);
        if (tx == null) {
            return new OpResult(false, "ERROR", "Transaction TX-" + txId + " not found", null, -1, null);
        }
        if (tx.getStatus() != Transaction.Status.ACTIVE) {
            return new OpResult(false, "ERROR", "TX-" + txId + " is already " + tx.getStatus(), null, -1, null);
        }

        if (tx.getDeletedKeys().contains(key)) {
            logger.log("MVCC_READ", "TX-" + txId + " read own uncommitted DELETE for '" + key + "'", "Snapshot v" + tx.getReadSnapshotTs());
            return new OpResult(true, "OK", "Key deleted in TX-" + txId + " write buffer", null, tx.getReadSnapshotTs(), null);
        }
        if (tx.getWriteBuffer().containsKey(key)) {
            String ownVal = tx.getWriteBuffer().get(key);
            logger.log("MVCC_READ", "TX-" + txId + " read own uncommitted write '" + key + "' = " + ownVal, "Snapshot v" + tx.getReadSnapshotTs());
            return new OpResult(true, "OK", "Read from TX-" + txId + " uncommitted write buffer", ownVal, tx.getReadSnapshotTs(), null);
        }

        VersionedValue visible = findVisibleVersion(key, tx.getReadSnapshotTs());
        VersionedValue latest = findLatestVersion(key);

        if (visible == null || visible.isDeleted()) {
            String extra = (latest != null && !latest.isDeleted())
                    ? "Latest global version is v" + latest.getVersion() + " (hidden by snapshot v" + tx.getReadSnapshotTs() + ")"
                    : "Key does not exist at snapshot v" + tx.getReadSnapshotTs();
            logger.log("MVCC_READ", "TX-" + txId + " GET '" + key + "' -> (nil) @ snapshot v" + tx.getReadSnapshotTs(), extra);
            return new OpResult(true, "NOT_FOUND", extra, null, tx.getReadSnapshotTs(), null);
        }

        String details = "Returned v" + visible.getVersion() + " for snapshot <= v" + tx.getReadSnapshotTs();
        if (latest != null && latest.getVersion() > visible.getVersion()) {
            details += " (isolated from newer global v" + latest.getVersion() + "!)";
        }
        logger.log("MVCC_READ", "TX-" + txId + " GET '" + key + "' -> '" + visible.getValue() + "' (v" + visible.getVersion() + ")", details);
        return new OpResult(true, "OK", details, visible.getValue(), visible.getVersion(), null);
    }

    public synchronized OpResult txSet(long txId, String key, String value) {
        return acquireAndBufferWrite(txId, key, value, false);
    }

    public synchronized OpResult txDelete(long txId, String key) {
        return acquireAndBufferWrite(txId, key, null, true);
    }

    private OpResult acquireAndBufferWrite(long txId, String key, String value, boolean isDelete) {
        Transaction tx = transactions.get(txId);
        if (tx == null) {
            return new OpResult(false, "ERROR", "Transaction TX-" + txId + " not found", null, -1, null);
        }
        if (tx.getStatus() != Transaction.Status.ACTIVE) {
            return new OpResult(false, "ERROR", "TX-" + txId + " is already " + tx.getStatus(), null, -1, null);
        }

        Long holder = exclusiveLocks.get(key);
        if (holder != null && holder != txId) {
            // Add edge: txId waits for holder
            deadlockDetector.addWaitEdge(txId, holder);
            List<Long> cycle = deadlockDetector.detectCycle(txId);

            if (!cycle.isEmpty()) {
                String cycleStr = formatCycle(cycle);
                logger.log(
                        "DEADLOCK_DETECTED",
                        "DEADLOCK! Cycle " + cycleStr + " -> aborting TX-" + txId,
                        "TX-" + txId + " requested lock on '" + key + "' held by TX-" + holder
                );
                abortInternal(tx, "Deadlock detected: " + cycleStr);
                return new OpResult(
                        false,
                        "DEADLOCK_ABORTED",
                        "Deadlock cycle detected (" + cycleStr + "). Aborted TX-" + txId + " and released its locks.",
                        null,
                        -1,
                        cycle
                );
            }

            tx.setWaitingOnKey(key);
            tx.setWaitingOnTxId(holder);
            logger.log(
                    "LOCK_WAIT",
                    "TX-" + txId + " waiting on '" + key + "' (locked by TX-" + holder + ")",
                    "Wait-For edge TX-" + txId + " -> TX-" + holder + " added (no cycle yet)"
            );
            return new OpResult(
                    false,
                    "WAITING",
                    "TX-" + txId + " is blocked waiting for TX-" + holder + " to release '" + key + "'",
                    null,
                    -1,
                    null
            );
        }

        // Acquire exclusive lock if not already held
        if (holder == null) {
            exclusiveLocks.put(key, txId);
            tx.getHeldLocks().add(key);
            logger.log(
                    "LOCK_ACQUIRED",
                    "TX-" + txId + " acquired exclusive write lock on '" + key + "'",
                    "Total locks held by TX-" + txId + ": " + tx.getHeldLocks().size()
            );
        }

        // Clear any old wait marker on this tx
        tx.setWaitingOnKey(null);
        tx.setWaitingOnTxId(null);

        if (isDelete) {
            tx.getWriteBuffer().remove(key);
            tx.getDeletedKeys().add(key);
            return new OpResult(true, "OK", "Buffered DELETE '" + key + "' in TX-" + txId, null, tx.getReadSnapshotTs(), null);
        } else {
            tx.getDeletedKeys().remove(key);
            tx.getWriteBuffer().put(key, value);
            return new OpResult(true, "OK", "Buffered SET '" + key + "' = '" + value + "' in TX-" + txId, value, tx.getReadSnapshotTs(), null);
        }
    }

    /**
     * Atomically commits all buffered writes to the WAL (with fsync), updates the B-Tree index,
     * publishes new MVCC versions at commitTs, and releases all exclusive locks.
     */
    public synchronized OpResult commit(long txId) throws IOException {
        Transaction tx = transactions.get(txId);
        if (tx == null) {
            return new OpResult(false, "ERROR", "Transaction TX-" + txId + " not found", null, -1, null);
        }
        if (tx.getStatus() != Transaction.Status.ACTIVE) {
            return new OpResult(false, "ERROR", "TX-" + txId + " is already " + tx.getStatus(), null, -1, null);
        }

        int opCount = tx.getWriteBuffer().size() + tx.getDeletedKeys().size();
        long commitTs = opCount > 0 ? globalVersion.incrementAndGet() : globalVersion.get();

        for (Map.Entry<String, String> entry : tx.getWriteBuffer().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            StorageRecord rec = wal.append("SET", txId, commitTs, key, value);
            btree.put(key, rec.getOffset());
            versionStore.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(new VersionedValue(commitTs, value, false, rec.getOffset(), txId));
            logger.log(
                    "WAL_APPEND",
                    "WAL SET '" + key + "' @ byte " + rec.getOffset() + " (v" + commitTs + ")",
                    "TX-" + txId + " | CRC32=" + String.format("%08x", rec.getCrc32()) + " | fsync OK"
            );
        }

        for (String key : tx.getDeletedKeys()) {
            StorageRecord rec = wal.append("DEL", txId, commitTs, key, "");
            btree.remove(key);
            versionStore.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(new VersionedValue(commitTs, null, true, rec.getOffset(), txId));
            logger.log(
                    "WAL_APPEND",
                    "WAL DEL tombstone '" + key + "' @ byte " + rec.getOffset() + " (v" + commitTs + ")",
                    "TX-" + txId + " | CRC32=" + String.format("%08x", rec.getCrc32()) + " | fsync OK"
            );
        }

        tx.setStatus(Transaction.Status.COMMITTED);
        releaseLocks(tx);

        logger.log(
                "TX_COMMIT",
                "Committed TX-" + txId + " at global v" + commitTs + " (" + opCount + " write(s))",
                "All write locks released"
        );
        return new OpResult(true, "COMMITTED", "TX-" + txId + " committed at v" + commitTs, null, commitTs, null);
    }

    public synchronized OpResult rollback(long txId) {
        Transaction tx = transactions.get(txId);
        if (tx == null) {
            return new OpResult(false, "ERROR", "Transaction TX-" + txId + " not found", null, -1, null);
        }
        if (tx.getStatus() != Transaction.Status.ACTIVE) {
            return new OpResult(false, "ERROR", "TX-" + txId + " is already " + tx.getStatus(), null, -1, null);
        }
        abortInternal(tx, "User requested rollback");
        logger.log("TX_ROLLBACK", "Rolled back TX-" + txId, "Discarded uncommitted writes and released locks");
        return new OpResult(true, "ABORTED", "TX-" + txId + " rolled back cleanly", null, -1, null);
    }

    private void abortInternal(Transaction tx, String reason) {
        tx.setStatus(Transaction.Status.ABORTED);
        tx.setAbortReason(reason);
        tx.getWriteBuffer().clear();
        tx.getDeletedKeys().clear();
        releaseLocks(tx);
    }

    private void releaseLocks(Transaction tx) {
        for (String lockedKey : tx.getHeldLocks()) {
            Long owner = exclusiveLocks.get(lockedKey);
            if (owner != null && owner == tx.getTxId()) {
                exclusiveLocks.remove(lockedKey);
            }
        }
        tx.getHeldLocks().clear();
        tx.setWaitingOnKey(null);
        tx.setWaitingOnTxId(null);
        deadlockDetector.removeTransaction(tx.getTxId());

        // Clear waiting status on any other transaction that was waiting on this tx
        for (Transaction other : transactions.values()) {
            if (other.getWaitingOnTxId() != null && other.getWaitingOnTxId() == tx.getTxId()) {
                other.setWaitingOnKey(null);
                other.setWaitingOnTxId(null);
            }
        }
    }

    /**
     * Auto-commit single SET (used by quick CLI / REST calls).
     */
    public synchronized long autoSet(String key, String value) throws IOException {
        Long holder = exclusiveLocks.get(key);
        if (holder != null) {
            throw new IllegalStateException("Key '" + key + "' is currently locked by active TX-" + holder);
        }
        long commitTs = globalVersion.incrementAndGet();
        StorageRecord rec = wal.append("SET", 0, commitTs, key, value);
        btree.put(key, rec.getOffset());
        versionStore.computeIfAbsent(key, k -> new ArrayList<>())
                .add(new VersionedValue(commitTs, value, false, rec.getOffset(), 0));
        logger.log(
                "WAL_APPEND",
                "SET '" + key + "' @ byte " + rec.getOffset() + " (v" + commitTs + ")",
                "CRC32=" + String.format("%08x", rec.getCrc32()) + " | B-Tree updated"
        );
        return rec.getOffset();
    }

    /**
     * Auto-commit single DELETE (tombstone).
     */
    public synchronized boolean autoDelete(String key) throws IOException {
        Long holder = exclusiveLocks.get(key);
        if (holder != null) {
            throw new IllegalStateException("Key '" + key + "' is currently locked by active TX-" + holder);
        }
        VersionedValue latest = findLatestVersion(key);
        if (latest == null || latest.isDeleted()) {
            return false;
        }
        long commitTs = globalVersion.incrementAndGet();
        StorageRecord rec = wal.append("DEL", 0, commitTs, key, "");
        btree.remove(key);
        versionStore.computeIfAbsent(key, k -> new ArrayList<>())
                .add(new VersionedValue(commitTs, null, true, rec.getOffset(), 0));
        logger.log(
                "WAL_APPEND",
                "DEL '" + key + "' tombstone @ byte " + rec.getOffset() + " (v" + commitTs + ")",
                "CRC32=" + String.format("%08x", rec.getCrc32()) + " | Removed from B-Tree"
        );
        return true;
    }

    public synchronized VersionedValue getLatestCommitted(String key) {
        VersionedValue latest = findLatestVersion(key);
        if (latest == null || latest.isDeleted()) {
            return null;
        }
        return latest;
    }

    /**
     * Returns a sorted map of all currently live key-value pairs (used for WAL compaction and UI).
     */
    public synchronized Map<String, String> getLiveEntriesMap() {
        Map<String, String> live = new TreeMap<>();
        for (Map.Entry<String, List<VersionedValue>> entry : versionStore.entrySet()) {
            List<VersionedValue> list = entry.getValue();
            if (!list.isEmpty()) {
                VersionedValue latest = list.get(list.size() - 1);
                if (!latest.isDeleted()) {
                    live.put(entry.getKey(), latest.getValue());
                }
            }
        }
        return live;
    }

    /**
     * Rebuilds MVCC latest offsets after WAL compaction.
     */
    public synchronized void updateOffsetsAfterCompaction(Map<String, Long> newOffsets) {
        btree.clear();
        for (Map.Entry<String, Long> entry : newOffsets.entrySet()) {
            String key = entry.getKey();
            long newOffset = entry.getValue();
            btree.put(key, newOffset);

            VersionedValue latest = findLatestVersion(key);
            if (latest != null && !latest.isDeleted()) {
                List<VersionedValue> list = versionStore.get(key);
                list.set(list.size() - 1, new VersionedValue(
                        latest.getVersion(), latest.getValue(), false, newOffset, latest.getTxId()
                ));
            }
        }
    }

    public synchronized void reset() {
        versionStore.clear();
        exclusiveLocks.clear();
        transactions.clear();
        deadlockDetector.clear();
        globalVersion.set(0);
        txIdGen.set(1);
    }

    public synchronized String transactionsToJson() {
        StringBuilder sb = new StringBuilder("[");
        List<Transaction> list = new ArrayList<>(transactions.values());
        int start = Math.max(0, list.size() - 12);
        boolean first = true;
        for (int i = list.size() - 1; i >= start; i--) {
            if (!first) sb.append(",");
            first = false;
            sb.append(list.get(i).toJson());
        }
        sb.append("]");
        return sb.toString();
    }

    public synchronized String locksToJson() {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Long> e : exclusiveLocks.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append(JsonUtil.quote(e.getKey())).append(":").append(e.getValue());
        }
        sb.append("}");
        return sb.toString();
    }

    public synchronized String liveEntriesToJson() {
        StringBuilder sb = new StringBuilder("[");
        Map<String, String> live = getLiveEntriesMap();
        boolean first = true;
        for (Map.Entry<String, String> e : live.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            String key = e.getKey();
            VersionedValue latest = findLatestVersion(key);
            int versionCount = versionStore.containsKey(key) ? versionStore.get(key).size() : 1;
            sb.append("{");
            sb.append("\"key\":").append(JsonUtil.quote(key)).append(",");
            sb.append("\"value\":").append(JsonUtil.quote(e.getValue())).append(",");
            sb.append("\"version\":").append(latest != null ? latest.getVersion() : 0).append(",");
            sb.append("\"offset\":").append(latest != null ? latest.getWalOffset() : -1).append(",");
            sb.append("\"versionsCount\":").append(versionCount);
            sb.append("}");
        }
        sb.append("]");
        return sb.toString();
    }

    private VersionedValue findVisibleVersion(String key, long snapshotTs) {
        List<VersionedValue> versions = versionStore.get(key);
        if (versions == null || versions.isEmpty()) {
            return null;
        }
        for (int i = versions.size() - 1; i >= 0; i--) {
            VersionedValue vv = versions.get(i);
            if (vv.getVersion() <= snapshotTs) {
                return vv;
            }
        }
        return null;
    }

    private VersionedValue findLatestVersion(String key) {
        List<VersionedValue> versions = versionStore.get(key);
        if (versions == null || versions.isEmpty()) {
            return null;
        }
        return versions.get(versions.size() - 1);
    }

    private void trimTransactionHistory() {
        if (transactions.size() <= 40) {
            return;
        }
        List<Long> toRemove = new ArrayList<>();
        for (Transaction tx : transactions.values()) {
            if (tx.getStatus() != Transaction.Status.ACTIVE) {
                toRemove.add(tx.getTxId());
                if (transactions.size() - toRemove.size() <= 30) {
                    break;
                }
            }
        }
        for (Long id : toRemove) {
            transactions.remove(id);
        }
    }

    private static String formatCycle(List<Long> cycle) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cycle.size(); i++) {
            if (i > 0) sb.append(" -> ");
            sb.append("TX-").append(cycle.get(i));
        }
        return sb.toString();
    }
}
