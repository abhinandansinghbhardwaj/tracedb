package com.tracedb.bench;

import com.tracedb.concurrency.Transaction;
import com.tracedb.concurrency.TransactionManager;
import com.tracedb.engine.TraceDBEngine;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Self-contained automated verification suite testing:
 *   1. Crash Recovery & WAL Replay
 *   2. CRC32 Checksum Corruption Detection
 *   3. Atomic WAL Compaction
 *   4. B-Tree Stress Test (Inserts, Splits, Range Queries, Deletes)
 *   5. MVCC Snapshot Isolation
 *   6. DFS Wait-For Graph Deadlock Detection
 */
public class TraceDBTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void runAll() {
        passed = 0;
        failed = 0;

        System.out.println("==========================================================");
        System.out.println("  TraceDB Automated Engineering Test Suite");
        System.out.println("==========================================================");

        runTest("1. WAL Persistence & Crash Recovery", TraceDBTest::testCrashRecovery);
        runTest("2. CRC32 Corruption Tolerance", TraceDBTest::testCrcCorruptionDetection);
        runTest("3. Atomic WAL Compaction", TraceDBTest::testWalCompaction);
        runTest("4. B-Tree Stress Test (5,000 keys + range + delete)", TraceDBTest::testBTreeStress);
        runTest("5. MVCC Snapshot Isolation", TraceDBTest::testMvccSnapshotIsolation);
        runTest("6. DFS Deadlock Detection & Victim Abort", TraceDBTest::testDeadlockDetection);

        System.out.println("----------------------------------------------------------");
        System.out.printf("Results: %d PASSED, %d FAILED%n", passed, failed);
        System.out.println("==========================================================");

        if (failed > 0) {
            System.exit(1);
        }
    }

    @FunctionalInterface
    private interface TestRunnable {
        void run() throws Exception;
    }

    private static void runTest(String name, TestRunnable test) {
        try {
            test.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + t.getMessage());
            t.printStackTrace(System.out);
        }
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " | expected=" + expected + ", actual=" + actual);
        }
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }

    private static void testCrashRecovery() throws IOException {
        Path wal = Files.createTempFile("tracedb-test-recovery-", ".wal");
        try {
            TraceDBEngine db1 = new TraceDBEngine(wal.toString(), 3, true);
            db1.set("name", "Abhinandan");
            db1.set("role", "Systems Engineer");
            db1.set("temp", "discard-me");
            db1.delete("temp");

            // Simulate sudden restart by opening a brand new engine instance on the same WAL
            TraceDBEngine db2 = new TraceDBEngine(wal.toString(), 3, true);
            assertEq("Abhinandan", db2.get("name"), "Key 'name' should survive crash recovery");
            assertEq("Systems Engineer", db2.get("role"), "Key 'role' should survive crash recovery");
            assertEq(null, db2.get("temp"), "Deleted key 'temp' must stay deleted after recovery");
            assertEq(2, db2.getBTree().size(), "Recovered B-Tree key count mismatch");
        } finally {
            Files.deleteIfExists(wal);
        }
    }

    private static void testCrcCorruptionDetection() throws IOException {
        Path wal = Files.createTempFile("tracedb-test-crc-", ".wal");
        try {
            TraceDBEngine db1 = new TraceDBEngine(wal.toString(), 3, true);
            db1.set("alpha", "good-value");

            // Append a simulated torn/corrupted tail write
            try (FileOutputStream fos = new FileOutputStream(wal.toFile(), true)) {
                fos.write("deadbeef|SET|9|99|corrupt|broken_payload\n".getBytes(StandardCharsets.UTF_8));
            }

            TraceDBEngine db2 = new TraceDBEngine(wal.toString(), 3, true);
            assertEq("good-value", db2.get("alpha"), "Valid record before corruption must recover");
            assertEq(null, db2.get("corrupt"), "Corrupted record must be rejected by CRC32");
            assertEq(1, db2.getWal().getCorruptedRecordCount(), "Should count exactly 1 corrupted record");
        } finally {
            Files.deleteIfExists(wal);
        }
    }

    private static void testWalCompaction() throws IOException {
        Path wal = Files.createTempFile("tracedb-test-compact-", ".wal");
        try {
            TraceDBEngine db = new TraceDBEngine(wal.toString(), 3, false);
            for (int i = 0; i < 100; i++) {
                db.set("counter", "val-" + i);
            }
            db.set("obsolete", "delete-soon");
            db.delete("obsolete");

            long sizeBefore = db.getWal().getFileSizeBytes();
            long reclaimed = db.compact();
            long sizeAfter = db.getWal().getFileSizeBytes();

            assertTrue(reclaimed > 0, "Compaction should reclaim disk space");
            assertTrue(sizeAfter < sizeBefore, "WAL file should shrink after compaction");
            assertEq("val-99", db.get("counter"), "Latest value must remain readable after compaction");
            assertEq(null, db.get("obsolete"), "Deleted key must stay absent after compaction");
        } finally {
            Files.deleteIfExists(wal);
        }
    }

    private static void testBTreeStress() throws IOException {
        Path wal = Files.createTempFile("tracedb-test-btree-", ".wal");
        try {
            TraceDBEngine db = new TraceDBEngine(wal.toString(), 4, false);
            db.getTraceLogger().setEnabled(false);

            int count = 5000;
            for (int i = 0; i < count; i++) {
                String key = String.format("k%05d", (i * 37) % count); // Scrambled insert order
                db.set(key, "v-" + key);
            }
            assertEq(count, db.getBTree().size(), "B-Tree should contain all 5,000 keys");
            assertTrue(db.getBTree().getSplitCount() > 50, "B-Tree should have performed multiple node splits");

            for (int i = 0; i < 200; i++) {
                String key = String.format("k%05d", i * 25);
                assertEq("v-" + key, db.get(key), "Lookup mismatch for " + key);
            }

            List<Map.Entry<String, String>> range = db.range("k00100", "k00109");
            assertEq(10, range.size(), "Range query [k00100..k00109] should return 10 items");

            for (int i = 0; i < 1000; i++) {
                String key = String.format("k%05d", i);
                assertTrue(db.delete(key), "Delete should succeed for " + key);
            }
            assertEq(count - 1000, db.getBTree().size(), "B-Tree size mismatch after 1,000 deletes");
            assertEq(null, db.get("k00042"), "Deleted key must return null");
            assertEq("v-k02500", db.get("k02500"), "Remaining key must still be readable");
        } finally {
            Files.deleteIfExists(wal);
        }
    }

    private static void testMvccSnapshotIsolation() throws IOException {
        Path wal = Files.createTempFile("tracedb-test-mvcc-", ".wal");
        try {
            TraceDBEngine db = new TraceDBEngine(wal.toString(), 3, true);
            db.set("balance", "1000");

            Transaction tx1 = db.beginTransaction(); // Snapshot at v1
            Transaction tx2 = db.beginTransaction(); // Snapshot at v1

            // TX-2 modifies balance and commits at v2
            TransactionManager.OpResult setRes = db.txSet(tx2.getTxId(), "balance", "2500");
            assertTrue(setRes.isSuccess(), "TX-2 SET should succeed");
            TransactionManager.OpResult commitRes = db.commitTransaction(tx2.getTxId());
            assertTrue(commitRes.isSuccess(), "TX-2 COMMIT should succeed");

            // TX-1 must STILL see its isolated snapshot (1000), not 2500!
            TransactionManager.OpResult tx1Read = db.txGet(tx1.getTxId(), "balance");
            assertEq("1000", tx1Read.getValue(), "TX-1 must read consistent MVCC snapshot (1000)");

            // A brand-new TX-3 started after TX-2 commits sees 2500
            Transaction tx3 = db.beginTransaction();
            TransactionManager.OpResult tx3Read = db.txGet(tx3.getTxId(), "balance");
            assertEq("2500", tx3Read.getValue(), "TX-3 must see newly committed balance (2500)");

            db.commitTransaction(tx1.getTxId());
            db.commitTransaction(tx3.getTxId());
        } finally {
            Files.deleteIfExists(wal);
        }
    }

    private static void testDeadlockDetection() throws IOException {
        Path wal = Files.createTempFile("tracedb-test-deadlock-", ".wal");
        try {
            TraceDBEngine db = new TraceDBEngine(wal.toString(), 3, true);
            db.set("acctA", "500");
            db.set("acctB", "500");

            Transaction tx1 = db.beginTransaction();
            Transaction tx2 = db.beginTransaction();

            // TX-1 locks acctA; TX-2 locks acctB
            assertTrue(db.txSet(tx1.getTxId(), "acctA", "400").isSuccess(), "TX-1 locks acctA");
            assertTrue(db.txSet(tx2.getTxId(), "acctB", "400").isSuccess(), "TX-2 locks acctB");

            // TX-1 tries to write acctB -> waits on TX-2 (edge TX-1 -> TX-2)
            TransactionManager.OpResult waitRes = db.txSet(tx1.getTxId(), "acctB", "600");
            assertEq("WAITING", waitRes.getStatus(), "TX-1 should enter WAITING state on acctB");

            // TX-2 tries to write acctA -> creates cycle TX-2 -> TX-1 -> TX-2!
            TransactionManager.OpResult deadlockRes = db.txSet(tx2.getTxId(), "acctA", "600");
            assertEq("DEADLOCK_ABORTED", deadlockRes.getStatus(), "DFS must detect deadlock and abort TX-2");
            assertTrue(deadlockRes.getDeadlockCycle().size() >= 3, "Deadlock cycle must be reported");

            // Now that TX-2 was aborted and released acctB, TX-1 can acquire acctB and commit cleanly!
            assertTrue(db.txSet(tx1.getTxId(), "acctB", "600").isSuccess(), "TX-1 should now acquire acctB");
            assertTrue(db.commitTransaction(tx1.getTxId()).isSuccess(), "TX-1 should commit cleanly");
            assertEq("400", db.get("acctA"), "Committed acctA should be 400");
            assertEq("600", db.get("acctB"), "Committed acctB should be 600");
        } finally {
            Files.deleteIfExists(wal);
        }
    }
}
