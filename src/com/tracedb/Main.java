package com.tracedb;

import com.tracedb.bench.Benchmark;
import com.tracedb.bench.TraceDBTest;
import com.tracedb.concurrency.Transaction;
import com.tracedb.concurrency.TransactionManager;
import com.tracedb.engine.TraceDBEngine;
import com.tracedb.server.WebServer;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Scanner;

/**
 * TraceDB Entry Point.
 *
 * Modes:
 *   --web   (default) Launch the Live Visual Debugger at http://localhost:8080
 *   --cli   Launch the interactive terminal database shell
 *   --test  Run the automated test suite (WAL recovery, CRC32, B-Tree, MVCC, Deadlock)
 *   --bench Run the 50,000-record Linear Scan vs. B-Tree performance benchmark
 */
public class Main {

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0].toLowerCase() : "--web";

        try {
            switch (mode) {
                case "--test":
                    TraceDBTest.runAll();
                    break;
                case "--bench":
                    int records = args.length > 1 ? Integer.parseInt(args[1]) : 50000;
                    Benchmark.runAndPrint(records, 1000);
                    break;
                case "--cli":
                    runCli();
                    break;
                case "--web":
                default:
                    int port = 8080;
                    if (args.length > 1) {
                        port = Integer.parseInt(args[1]);
                    }
                    TraceDBEngine engine = new TraceDBEngine("data.wal", 3, true);
                    WebServer server = new WebServer(engine, port, "web");
                    server.start();
                    break;
            }
        } catch (Exception e) {
            System.err.println("TraceDB fatal error: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void runCli() throws IOException {
        TraceDBEngine db = new TraceDBEngine("data.wal", 3, true);
        Scanner scanner = new Scanner(System.in);

        System.out.println("==========================================================");
        System.out.println("  TraceDB v1.0 Interactive Shell");
        System.out.println("==========================================================");
        System.out.println("KV Commands   : SET <k> <v> | GET <k> | DEL <k> | RANGE <k1> <k2> | COMPACT | STATS");
        System.out.println("TX Commands   : BEGIN | TXSET <id> <k> <v> | TXGET <id> <k> | COMMIT <id> | ROLLBACK <id>");
        System.out.println("Utilities     : SEED | BENCH | EXIT");
        System.out.println("----------------------------------------------------------");

        while (true) {
            System.out.print("tracedb> ");
            if (!scanner.hasNextLine()) break;
            String line = scanner.nextLine().trim();
            if (line.isEmpty()) continue;

            String[] parts = line.split("\\s+");
            String cmd = parts[0].toUpperCase();

            try {
                switch (cmd) {
                    case "SET": {
                        String[] kv = line.split("\\s+", 3);
                        if (kv.length < 3) {
                            System.out.println("Usage: SET <key> <value>");
                        } else {
                            long offset = db.set(kv[1], kv[2]);
                            System.out.println("OK (wal_offset=" + offset + ")");
                        }
                        break;
                    }
                    case "GET": {
                        if (parts.length < 2) {
                            System.out.println("Usage: GET <key>");
                        } else {
                            String val = db.get(parts[1]);
                            System.out.println(val != null ? val : "(nil)");
                        }
                        break;
                    }
                    case "DEL": {
                        if (parts.length < 2) {
                            System.out.println("Usage: DEL <key>");
                        } else {
                            System.out.println(db.delete(parts[1]) ? "DELETED" : "(not found)");
                        }
                        break;
                    }
                    case "RANGE": {
                        if (parts.length < 3) {
                            System.out.println("Usage: RANGE <startKey> <endKey>");
                        } else {
                            List<Map.Entry<String, String>> items = db.range(parts[1], parts[2]);
                            if (items.isEmpty()) {
                                System.out.println("(empty range)");
                            } else {
                                for (Map.Entry<String, String> e : items) {
                                    System.out.println("  " + e.getKey() + " => " + e.getValue());
                                }
                            }
                        }
                        break;
                    }
                    case "COMPACT": {
                        long reclaimed = db.compact();
                        System.out.println("Compacted WAL. Reclaimed " + reclaimed + " bytes.");
                        break;
                    }
                    case "STATS": {
                        System.out.printf("Keys=%d | B-Tree Height=%d | Nodes=%d | Splits=%d | WAL=%d bytes | GlobalVersion=v%d%n",
                                db.getBTree().size(),
                                db.getBTree().height(),
                                db.getBTree().nodeCount(),
                                db.getBTree().getSplitCount(),
                                db.getWal().getFileSizeBytes(),
                                db.getTransactionManager().getGlobalVersion());
                        break;
                    }
                    case "SEED": {
                        db.seedDemoData();
                        System.out.println("Seeded 8 demo records into TraceDB.");
                        break;
                    }
                    case "BEGIN": {
                        Transaction tx = db.beginTransaction();
                        System.out.println("Started TX-" + tx.getTxId() + " (snapshot @ v" + tx.getReadSnapshotTs() + ")");
                        break;
                    }
                    case "TXSET": {
                        String[] txParts = line.split("\\s+", 4);
                        if (txParts.length < 4) {
                            System.out.println("Usage: TXSET <txId> <key> <value>");
                        } else {
                            long txId = Long.parseLong(txParts[1]);
                            TransactionManager.OpResult res = db.txSet(txId, txParts[2], txParts[3]);
                            System.out.println("[" + res.getStatus() + "] " + res.getMessage());
                        }
                        break;
                    }
                    case "TXGET": {
                        if (parts.length < 3) {
                            System.out.println("Usage: TXGET <txId> <key>");
                        } else {
                            long txId = Long.parseLong(parts[1]);
                            TransactionManager.OpResult res = db.txGet(txId, parts[2]);
                            System.out.println("[" + res.getStatus() + "] "
                                    + (res.getValue() != null ? res.getValue() : "(nil)")
                                    + " (" + res.getMessage() + ")");
                        }
                        break;
                    }
                    case "COMMIT": {
                        if (parts.length < 2) {
                            System.out.println("Usage: COMMIT <txId>");
                        } else {
                            TransactionManager.OpResult res = db.commitTransaction(Long.parseLong(parts[1]));
                            System.out.println("[" + res.getStatus() + "] " + res.getMessage());
                        }
                        break;
                    }
                    case "ROLLBACK": {
                        if (parts.length < 2) {
                            System.out.println("Usage: ROLLBACK <txId>");
                        } else {
                            TransactionManager.OpResult res = db.rollbackTransaction(Long.parseLong(parts[1]));
                            System.out.println("[" + res.getStatus() + "] " + res.getMessage());
                        }
                        break;
                    }
                    case "BENCH": {
                        Benchmark.runAndPrint(50000, 1000);
                        break;
                    }
                    case "EXIT":
                    case "QUIT":
                        System.out.println("Shutting down TraceDB.");
                        scanner.close();
                        return;
                    default:
                        System.out.println("Unknown command: " + cmd);
                }
            } catch (Exception e) {
                System.out.println("Error: " + e.getMessage());
            }
        }
    }
}
