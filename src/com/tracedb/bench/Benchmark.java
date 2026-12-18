package com.tracedb.bench;

import com.tracedb.engine.TraceDBEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Benchmarks sequential linear scan lookups vs. TraceDB's custom B-Tree index
 * across N records and Q randomized point queries.
 */
public class Benchmark {

    public static final class Result {
        public final int recordCount;
        public final int queryCount;
        public final double insertTimeMs;
        public final double writesPerSec;
        public final double linearScanMs;
        public final double btreeLookupMs;
        public final double speedupFactor;
        public final double latencyReductionPct;
        public final int btreeHeight;
        public final int btreeSplits;

        public Result(int recordCount, int queryCount, double insertTimeMs, double writesPerSec,
                      double linearScanMs, double btreeLookupMs, double speedupFactor,
                      double latencyReductionPct, int btreeHeight, int btreeSplits) {
            this.recordCount = recordCount;
            this.queryCount = queryCount;
            this.insertTimeMs = insertTimeMs;
            this.writesPerSec = writesPerSec;
            this.linearScanMs = linearScanMs;
            this.btreeLookupMs = btreeLookupMs;
            this.speedupFactor = speedupFactor;
            this.latencyReductionPct = latencyReductionPct;
            this.btreeHeight = btreeHeight;
            this.btreeSplits = btreeSplits;
        }

        public String toJson() {
            return String.format(
                    "{\"recordCount\":%d,\"queryCount\":%d,\"insertTimeMs\":%.2f,\"writesPerSec\":%.0f,"
                            + "\"linearScanMs\":%.2f,\"btreeLookupMs\":%.2f,\"speedupFactor\":%.1f,"
                            + "\"latencyReductionPct\":%.2f,\"btreeHeight\":%d,\"btreeSplits\":%d}",
                    recordCount, queryCount, insertTimeMs, writesPerSec,
                    linearScanMs, btreeLookupMs, speedupFactor,
                    latencyReductionPct, btreeHeight, btreeSplits
            );
        }
    }

    public static Result run(int recordCount, int queryCount) throws IOException {
        Path tempWal = Files.createTempFile("tracedb-bench-", ".wal");
        try {
            // Use degree t=16 and buffered WAL writes for bulk insert benchmark
            TraceDBEngine engine = new TraceDBEngine(tempWal.toString(), 16, false);
            engine.getTraceLogger().setEnabled(false);

            List<String> linearKeys = new ArrayList<>(recordCount);
            List<String> linearVals = new ArrayList<>(recordCount);

            long t0 = System.nanoTime();
            for (int i = 0; i < recordCount; i++) {
                String k = String.format("key:%06d", i);
                String v = "payload_value_" + i;
                engine.set(k, v);
                linearKeys.add(k);
                linearVals.add(v);
            }
            long t1 = System.nanoTime();
            double insertMs = (t1 - t0) / 1_000_000.0;
            double writesPerSec = recordCount / (insertMs / 1000.0);

            // Prepare deterministic random query keys
            Random rng = new Random(42);
            String[] queries = new String[queryCount];
            for (int i = 0; i < queryCount; i++) {
                queries[i] = String.format("key:%06d", rng.nextInt(recordCount));
            }

            // 1. Sequential Linear Scan benchmark
            long l0 = System.nanoTime();
            int linearHits = 0;
            for (String q : queries) {
                for (int i = linearKeys.size() - 1; i >= 0; i--) {
                    if (linearKeys.get(i).equals(q)) {
                        if (linearVals.get(i) != null) {
                            linearHits++;
                        }
                        break;
                    }
                }
            }
            long l1 = System.nanoTime();
            double linearMs = (l1 - l0) / 1_000_000.0;

            // 2. B-Tree O(log N) Index Lookup benchmark
            long b0 = System.nanoTime();
            int btreeHits = 0;
            for (String q : queries) {
                Long offset = engine.getBTree().get(q);
                if (offset != null) {
                    btreeHits++;
                }
            }
            long b1 = System.nanoTime();
            double btreeMs = Math.max(0.01, (b1 - b0) / 1_000_000.0);

            if (linearHits != btreeHits) {
                throw new IllegalStateException("Benchmark hit mismatch: linear=" + linearHits + " btree=" + btreeHits);
            }

            double speedup = linearMs / btreeMs;
            double reductionPct = Math.max(0.0, (1.0 - (btreeMs / Math.max(0.01, linearMs))) * 100.0);

            return new Result(
                    recordCount,
                    queryCount,
                    insertMs,
                    writesPerSec,
                    linearMs,
                    btreeMs,
                    speedup,
                    reductionPct,
                    engine.getBTree().height(),
                    engine.getBTree().getSplitCount()
            );
        } finally {
            Files.deleteIfExists(tempWal);
        }
    }

    public static void runAndPrint(int recordCount, int queryCount) throws IOException {
        System.out.println("==========================================================");
        System.out.println("  TraceDB Performance Benchmark (Linear Scan vs B-Tree)");
        System.out.println("==========================================================");
        System.out.printf("Inserting %,d records and running %,d randomized lookups...%n%n", recordCount, queryCount);

        Result r = run(recordCount, queryCount);

        System.out.printf("Bulk Insert (%,d keys)   : %.2f ms (%,.0f writes/sec)%n", r.recordCount, r.insertTimeMs, r.writesPerSec);
        System.out.printf("B-Tree Height / Splits   : height=%d, splits=%d%n", r.btreeHeight, r.btreeSplits);
        System.out.println("----------------------------------------------------------");
        System.out.printf("Linear Scan (%,d queries): %.2f ms%n", r.queryCount, r.linearScanMs);
        System.out.printf("B-Tree Index (%,d queries): %.2f ms%n", r.queryCount, r.btreeLookupMs);
        System.out.println("----------------------------------------------------------");
        System.out.printf("Speedup                  : %.1fx faster%n", r.speedupFactor);
        System.out.printf("Lookup Latency Reduction : %.2f%%%n", r.latencyReductionPct);
        System.out.println("==========================================================");
    }
}
