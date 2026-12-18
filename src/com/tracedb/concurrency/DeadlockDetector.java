package com.tracedb.concurrency;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maintains a directed Wait-For Graph (waiterTx -> holderTx) and detects
 * deadlock cycles in real time using Depth-First Search (DFS) recursion stack tracking.
 */
public class DeadlockDetector {

    private final Map<Long, Set<Long>> waitForGraph = new LinkedHashMap<>();
    private List<Long> lastDetectedCycle = Collections.emptyList();

    public synchronized void addWaitEdge(long waiterTxId, long holderTxId) {
        if (waiterTxId == holderTxId) {
            return;
        }
        waitForGraph.computeIfAbsent(waiterTxId, k -> new LinkedHashSet<>()).add(holderTxId);
    }

    public synchronized void removeWaitEdge(long waiterTxId, long holderTxId) {
        Set<Long> targets = waitForGraph.get(waiterTxId);
        if (targets != null) {
            targets.remove(holderTxId);
            if (targets.isEmpty()) {
                waitForGraph.remove(waiterTxId);
            }
        }
    }

    public synchronized void removeTransaction(long txId) {
        waitForGraph.remove(txId);
        List<Long> emptyKeys = new ArrayList<>();
        for (Map.Entry<Long, Set<Long>> entry : waitForGraph.entrySet()) {
            entry.getValue().remove(txId);
            if (entry.getValue().isEmpty()) {
                emptyKeys.add(entry.getKey());
            }
        }
        for (Long k : emptyKeys) {
            waitForGraph.remove(k);
        }
    }

    public synchronized void clear() {
        waitForGraph.clear();
        lastDetectedCycle = Collections.emptyList();
    }

    public synchronized List<Long> getLastDetectedCycle() {
        return new ArrayList<>(lastDetectedCycle);
    }

    public synchronized void clearLastDetectedCycle() {
        lastDetectedCycle = Collections.emptyList();
    }

    /**
     * Runs DFS starting from startTxId to check whether a cycle exists in the Wait-For Graph.
     *
     * @return ordered transaction IDs forming the cycle (e.g., [2, 1, 2]), or empty list if acyclic.
     */
    public synchronized List<Long> detectCycle(long startTxId) {
        Set<Long> visited = new HashSet<>();
        List<Long> path = new ArrayList<>();
        Map<Long, Integer> pathIndex = new HashMap<>();

        List<Long> cycle = dfs(startTxId, visited, path, pathIndex);
        if (!cycle.isEmpty()) {
            lastDetectedCycle = new ArrayList<>(cycle);
        }
        return cycle;
    }

    private List<Long> dfs(long current, Set<Long> visited, List<Long> path, Map<Long, Integer> pathIndex) {
        visited.add(current);
        pathIndex.put(current, path.size());
        path.add(current);

        Set<Long> neighbors = waitForGraph.get(current);
        if (neighbors != null) {
            for (Long next : neighbors) {
                if (pathIndex.containsKey(next)) {
                    int startIdx = pathIndex.get(next);
                    List<Long> cycle = new ArrayList<>(path.subList(startIdx, path.size()));
                    cycle.add(next);
                    return cycle;
                }
                if (!visited.contains(next)) {
                    List<Long> found = dfs(next, visited, path, pathIndex);
                    if (!found.isEmpty()) {
                        return found;
                    }
                }
            }
        }

        path.remove(path.size() - 1);
        pathIndex.remove(current);
        return Collections.emptyList();
    }

    public synchronized String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"edges\":[");
        boolean first = true;
        for (Map.Entry<Long, Set<Long>> entry : waitForGraph.entrySet()) {
            long from = entry.getKey();
            for (Long to : entry.getValue()) {
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"from\":").append(from).append(",\"to\":").append(to).append("}");
            }
        }
        sb.append("],\"lastCycle\":[");
        for (int i = 0; i < lastDetectedCycle.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(lastDetectedCycle.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }
}
