

# TraceDB — Custom Java Storage Engine with Live Visual Debugger

**TraceDB** is a lightweight, zero-dependency, ACID-compliant key-value storage engine written from scratch in pure Java, paired with an interactive real-time **Live Visual Debugger** web dashboard.

Instead of wrapping an existing database, TraceDB implements core database internals directly—**Write-Ahead Logging (WAL)** with CRC32 checksums and `fsync()`, a **custom balanced B-Tree index** mapping keys to exact disk byte offsets, **Multi-Version Concurrency Control (MVCC)** snapshot isolation, and a **DFS Wait-For Graph deadlock detector**.

---

## Key Engineering Features

* **Crash-Safe Write-Ahead Log (WAL):** Every write is appended to disk with a **CRC32 integrity checksum** and flushed via `fsync()` before updating memory. Torn or corrupted tail records from simulated crashes are automatically detected and skipped during startup replay.
* **Atomic WAL Compaction:** Reclaims disk space from repeated key overwrites and delete tombstones by rewriting only live entries to a temp file and atomically swapping it into place.
* **Custom Balanced B-Tree Index ($O(\log N)$):** Maps sorted keys directly to byte offsets inside `data.wal` for $O(1)$ random disk seeks (`RandomAccessFile`), supporting node splits, full rebalancing deletions, and lexicographical range queries.
* **ACID Transactions & MVCC Snapshot Isolation:** Readers read consistent historical versions (`version <= readSnapshotTs`) without blocking concurrent writers, while writers buffer uncommitted edits safely until `COMMIT`.
* **Real-Time Deadlock Detection (DFS):** Tracks exclusive write locks in a directed **Wait-For Graph** and runs Depth-First Search cycle detection on every lock conflict, automatically aborting the deadlock victim and releasing its locks.
* **Zero-Dependency Live Visual Debugger:** Built-in HTTP server (`com.sun.net.httpserver.HttpServer`) serving an interactive dashboard to watch B-Tree splits, MVCC snapshots, Wait-For Graph cycles, WAL CRC32 records, and live benchmarks in real time.

---

## Architecture Overview

```text
               +-------------------------------------------+
               |   Live Visual Debugger UI (HTML/CSS/JS)   |
               |  B-Tree SVG | MVCC Lab | Wait-For Graph   |
               +---------------------+---------------------+
                                     | REST API (HTTP)
               +---------------------v---------------------+
               |          WebServer / Interactive CLI       |
               +---------------------+---------------------+
                                     |
               +---------------------v---------------------+
               |               TraceDBEngine               |
               +------+--------------+--------------+------+
                      |              |              |
       +--------------v--+   +-------v-------+   +--v------------------+
       |  WriteAheadLog  |   |  BTreeIndex   |   | TransactionManager  |
       | CRC32 + fsync() |   | Key -> Offset |   | MVCC + DFS Deadlock |
       +-----------------+   +---------------+   +---------------------+
```

---

## Quick Start (Requires JDK 11+)

### 1. Run the Live Visual Debugger (Default)

**macOS / Linux:**
```bash
chmod +x run.sh
./run.sh
```

**Manual compile & run (macOS / Linux / Windows):**
```bash
mkdir -p out
javac -d out src/com/tracedb/*.java src/com/tracedb/*/*.java
java -cp out com.tracedb.Main --web
```

Open **[http://localhost:8080](http://localhost:8080)** in your browser:
1. Click **Seed Demo Data** to watch the B-Tree split live.
2. Click **Demo: MVCC Isolation** to watch `TX-A` read its isolated snapshot even after `TX-B` commits a newer value.
3. Click **Demo: Trigger Deadlock** to watch DFS detect a circular wait (`TX-B -> TX-A -> TX-B`), flash the Wait-For Graph red, and abort the victim cleanly.
4. Click **Run 20k Benchmark** to compare sequential linear scan latency against TraceDB's B-Tree index.

### 2. Run the Automated Test Suite

Verifies crash recovery, CRC32 corruption tolerance, atomic WAL compaction, a 5,000-key B-Tree stress test, MVCC snapshot isolation, and DFS deadlock detection:

```bash
java -cp out com.tracedb.Main --test
```

### 3. Run the 50,000-Record Performance Benchmark

```bash
java -cp out com.tracedb.Main --bench
```

### 4. Launch the Interactive CLI Shell

```bash
java -cp out com.tracedb.Main --cli
```

---

## Project Structure

```text
tracedb/
├── .gitignore
├── .vscode/settings.json
├── README.md
├── run.sh
├── src/com/tracedb/
│   ├── Main.java                       # Entry point (--web, --cli, --test, --bench)
│   ├── bench/
│   │   ├── Benchmark.java              # Linear scan vs. B-Tree performance benchmark
│   │   └── TraceDBTest.java            # Automated 6-part verification suite
│   ├── concurrency/
│   │   ├── DeadlockDetector.java       # Wait-For Graph + DFS cycle detection
│   │   ├── Transaction.java            # Transaction state, snapshot ts, write buffer
│   │   ├── TransactionManager.java     # MVCC versions, exclusive locks, commit/rollback
│   │   └── VersionedValue.java         # Immutable MVCC version entry
│   ├── engine/
│   │   ├── JsonUtil.java               # Zero-dependency JSON serializer/parser
│   │   ├── TraceDBEngine.java          # Core database facade & crash recovery
│   │   ├── TraceEvent.java             # Structured internal trace event
│   │   └── TraceLogger.java            # Thread-safe ring buffer for live debugging
│   ├── index/
│   │   └── BTreeIndex.java             # Balanced B-Tree (insert, split, delete, range)
│   ├── server/
│   │   └── WebServer.java              # Embedded HTTP server & REST endpoints
│   └── storage/
│       ├── StorageRecord.java          # WAL record model
│       └── WriteAheadLog.java          # Append-only WAL, CRC32, fsync(), compaction
└── web/
    ├── index.html                      # Live Visual Debugger layout
    ├── styles.css                      # Dark developer studio styling
    └── app.js                          # SVG B-Tree, Wait-For Graph & API client
```

https://github.com/user-attachments/assets/850d1014-c5b9-4990-8d2e-ee0e905ea97f


