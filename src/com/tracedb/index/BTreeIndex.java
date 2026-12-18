package com.tracedb.index;

import com.tracedb.engine.JsonUtil;
import com.tracedb.engine.TraceLogger;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Custom balanced B-Tree index mapping sorted String keys to exact byte offsets
 * in the Write-Ahead Log (WAL).
 *
 * Properties for minimum degree t (t >= 2):
 *  - Every node holds at most (2t - 1) keys and 2t children.
 *  - Every non-root node holds at least (t - 1) keys.
 *  - Lookups, insertions, and deletions run in O(log_t N) time.
 */
public class BTreeIndex {

    private final int t;
    private final TraceLogger logger;
    private Node root;
    private int nextNodeId;
    private int size;
    private int splitCount;

    public BTreeIndex(int minDegree, TraceLogger logger) {
        if (minDegree < 2) {
            throw new IllegalArgumentException("B-Tree minimum degree must be >= 2");
        }
        this.t = minDegree;
        this.logger = logger;
        this.nextNodeId = 1;
        this.root = new Node(nextNodeId++, true);
        this.size = 0;
        this.splitCount = 0;
    }

    public synchronized int getMinDegree() {
        return t;
    }

    public synchronized int size() {
        return size;
    }

    public synchronized int getSplitCount() {
        return splitCount;
    }

    public synchronized int height() {
        int h = 1;
        Node curr = root;
        while (!curr.leaf && !curr.children.isEmpty()) {
            h++;
            curr = curr.children.get(0);
        }
        return size == 0 ? 0 : h;
    }

    public synchronized int nodeCount() {
        return size == 0 ? 0 : countNodes(root);
    }

    private int countNodes(Node node) {
        int count = 1;
        for (Node child : node.children) {
            count += countNodes(child);
        }
        return count;
    }

    public synchronized void clear() {
        this.nextNodeId = 1;
        this.root = new Node(nextNodeId++, true);
        this.size = 0;
        this.splitCount = 0;
    }

    /**
     * Searches for a key in O(log N) time and returns its WAL disk byte offset, or null.
     */
    public synchronized Long get(String key) {
        return search(root, key);
    }

    private Long search(Node node, String key) {
        int i = 0;
        int n = node.keys.size();
        while (i < n && key.compareTo(node.keys.get(i)) > 0) {
            i++;
        }
        if (i < n && key.equals(node.keys.get(i))) {
            return node.offsets.get(i);
        }
        if (node.leaf) {
            return null;
        }
        return search(node.children.get(i), key);
    }

    /**
     * Inserts a new key-offset pair or updates the offset if the key already exists.
     */
    public synchronized void put(String key, long offset) {
        if (updateExisting(root, key, offset)) {
            return;
        }

        if (root.keys.size() == 2 * t - 1) {
            Node newRoot = new Node(nextNodeId++, false);
            newRoot.children.add(root);
            splitChild(newRoot, 0);
            root = newRoot;
            insertNonFull(root, key, offset);
        } else {
            insertNonFull(root, key, offset);
        }
        size++;
    }

    private boolean updateExisting(Node node, String key, long offset) {
        int i = 0;
        int n = node.keys.size();
        while (i < n && key.compareTo(node.keys.get(i)) > 0) {
            i++;
        }
        if (i < n && key.equals(node.keys.get(i))) {
            node.offsets.set(i, offset);
            return true;
        }
        if (node.leaf) {
            return false;
        }
        return updateExisting(node.children.get(i), key, offset);
    }

    private void splitChild(Node parent, int childIndex) {
        Node fullChild = parent.children.get(childIndex);
        Node rightNode = new Node(nextNodeId++, fullChild.leaf);

        String promotedKey = fullChild.keys.get(t - 1);
        Long promotedOffset = fullChild.offsets.get(t - 1);

        // Move right half of keys & offsets into rightNode
        for (int j = t; j < 2 * t - 1; j++) {
            rightNode.keys.add(fullChild.keys.get(j));
            rightNode.offsets.add(fullChild.offsets.get(j));
        }
        if (!fullChild.leaf) {
            for (int j = t; j < 2 * t; j++) {
                rightNode.children.add(fullChild.children.get(j));
            }
            fullChild.children.subList(t, fullChild.children.size()).clear();
        }

        fullChild.keys.subList(t - 1, fullChild.keys.size()).clear();
        fullChild.offsets.subList(t - 1, fullChild.offsets.size()).clear();

        parent.keys.add(childIndex, promotedKey);
        parent.offsets.add(childIndex, promotedOffset);
        parent.children.add(childIndex + 1, rightNode);

        splitCount++;
        if (logger != null) {
            logger.log(
                    "BTREE_SPLIT",
                    "Split node #" + fullChild.id + " -> promoted key '" + promotedKey + "'",
                    "New sibling node #" + rightNode.id + " created; total splits=" + splitCount
            );
        }
    }

    private void insertNonFull(Node node, String key, long offset) {
        int i = node.keys.size() - 1;
        if (node.leaf) {
            while (i >= 0 && key.compareTo(node.keys.get(i)) < 0) {
                i--;
            }
            node.keys.add(i + 1, key);
            node.offsets.add(i + 1, offset);
        } else {
            while (i >= 0 && key.compareTo(node.keys.get(i)) < 0) {
                i--;
            }
            int childIdx = i + 1;
            if (node.children.get(childIdx).keys.size() == 2 * t - 1) {
                splitChild(node, childIdx);
                if (key.compareTo(node.keys.get(childIdx)) > 0) {
                    childIdx++;
                }
            }
            insertNonFull(node.children.get(childIdx), key, offset);
        }
    }

    /**
     * Removes a key from the B-Tree while maintaining full B-Tree balance invariants.
     */
    public synchronized boolean remove(String key) {
        if (get(key) == null) {
            return false;
        }
        deleteFromNode(root, key);
        size--;
        if (root.keys.isEmpty() && !root.leaf) {
            root = root.children.get(0);
        }
        return true;
    }

    private void deleteFromNode(Node node, String key) {
        int idx = 0;
        while (idx < node.keys.size() && node.keys.get(idx).compareTo(key) < 0) {
            idx++;
        }

        if (idx < node.keys.size() && node.keys.get(idx).equals(key)) {
            if (node.leaf) {
                node.keys.remove(idx);
                node.offsets.remove(idx);
            } else {
                Node leftChild = node.children.get(idx);
                Node rightChild = node.children.get(idx + 1);
                if (leftChild.keys.size() >= t) {
                    Node curr = leftChild;
                    while (!curr.leaf) {
                        curr = curr.children.get(curr.children.size() - 1);
                    }
                    int last = curr.keys.size() - 1;
                    String predKey = curr.keys.get(last);
                    Long predOffset = curr.offsets.get(last);
                    node.keys.set(idx, predKey);
                    node.offsets.set(idx, predOffset);
                    deleteFromNode(leftChild, predKey);
                } else if (rightChild.keys.size() >= t) {
                    Node curr = rightChild;
                    while (!curr.leaf) {
                        curr = curr.children.get(0);
                    }
                    String succKey = curr.keys.get(0);
                    Long succOffset = curr.offsets.get(0);
                    node.keys.set(idx, succKey);
                    node.offsets.set(idx, succOffset);
                    deleteFromNode(rightChild, succKey);
                } else {
                    mergeChildren(node, idx);
                    deleteFromNode(leftChild, key);
                }
            }
        } else {
            if (node.leaf) {
                return;
            }
            boolean isLastChild = (idx == node.keys.size());
            if (node.children.get(idx).keys.size() < t) {
                fillChild(node, idx);
            }
            if (isLastChild && idx > node.keys.size()) {
                deleteFromNode(node.children.get(idx - 1), key);
            } else {
                deleteFromNode(node.children.get(idx), key);
            }
        }
    }

    private void fillChild(Node node, int idx) {
        if (idx > 0 && node.children.get(idx - 1).keys.size() >= t) {
            borrowFromPrev(node, idx);
        } else if (idx < node.keys.size() && node.children.get(idx + 1).keys.size() >= t) {
            borrowFromNext(node, idx);
        } else {
            if (idx < node.keys.size()) {
                mergeChildren(node, idx);
            } else {
                mergeChildren(node, idx - 1);
            }
        }
    }

    private void borrowFromPrev(Node node, int idx) {
        Node child = node.children.get(idx);
        Node sibling = node.children.get(idx - 1);

        child.keys.add(0, node.keys.get(idx - 1));
        child.offsets.add(0, node.offsets.get(idx - 1));

        if (!child.leaf) {
            child.children.add(0, sibling.children.remove(sibling.children.size() - 1));
        }

        node.keys.set(idx - 1, sibling.keys.remove(sibling.keys.size() - 1));
        node.offsets.set(idx - 1, sibling.offsets.remove(sibling.offsets.size() - 1));
    }

    private void borrowFromNext(Node node, int idx) {
        Node child = node.children.get(idx);
        Node sibling = node.children.get(idx + 1);

        child.keys.add(node.keys.get(idx));
        child.offsets.add(node.offsets.get(idx));

        if (!child.leaf) {
            child.children.add(sibling.children.remove(0));
        }

        node.keys.set(idx, sibling.keys.remove(0));
        node.offsets.set(idx, sibling.offsets.remove(0));
    }

    private void mergeChildren(Node node, int idx) {
        Node child = node.children.get(idx);
        Node sibling = node.children.get(idx + 1);

        child.keys.add(node.keys.remove(idx));
        child.offsets.add(node.offsets.remove(idx));

        child.keys.addAll(sibling.keys);
        child.offsets.addAll(sibling.offsets);

        if (!child.leaf) {
            child.children.addAll(sibling.children);
        }
        node.children.remove(idx + 1);
    }

    /**
     * Returns all keys in lexicographical range [startKey, endKey] inclusive.
     */
    public synchronized List<Map.Entry<String, Long>> rangeQuery(String startKey, String endKey) {
        List<Map.Entry<String, Long>> result = new ArrayList<>();
        rangeTraverse(root, startKey, endKey, result);
        return result;
    }

    private void rangeTraverse(Node node, String startKey, String endKey,
                               List<Map.Entry<String, Long>> result) {
        int n = node.keys.size();
        for (int i = 0; i < n; i++) {
            String k = node.keys.get(i);
            if (!node.leaf && k.compareTo(startKey) > 0) {
                rangeTraverse(node.children.get(i), startKey, endKey, result);
            }
            if (k.compareTo(startKey) >= 0 && k.compareTo(endKey) <= 0) {
                result.add(new AbstractMap.SimpleEntry<>(k, node.offsets.get(i)));
            }
            if (k.compareTo(endKey) > 0) {
                return;
            }
        }
        if (!node.leaf && !node.children.isEmpty()) {
            rangeTraverse(node.children.get(n), startKey, endKey, result);
        }
    }

    /**
     * Returns all entries in sorted key order.
     */
    public synchronized List<Map.Entry<String, Long>> getAllSorted() {
        List<Map.Entry<String, Long>> result = new ArrayList<>();
        inOrder(root, result);
        return result;
    }

    private void inOrder(Node node, List<Map.Entry<String, Long>> result) {
        int n = node.keys.size();
        for (int i = 0; i < n; i++) {
            if (!node.leaf) {
                inOrder(node.children.get(i), result);
            }
            result.add(new AbstractMap.SimpleEntry<>(node.keys.get(i), node.offsets.get(i)));
        }
        if (!node.leaf && !node.children.isEmpty()) {
            inOrder(node.children.get(n), result);
        }
    }

    /**
     * Serializes the entire B-Tree hierarchy to JSON for live SVG rendering.
     */
    public synchronized String toJson() {
        return nodeToJson(root);
    }

    private String nodeToJson(Node node) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"id\":").append(node.id).append(",");
        sb.append("\"leaf\":").append(node.leaf).append(",");
        sb.append("\"keys\":[");
        for (int i = 0; i < node.keys.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(JsonUtil.quote(node.keys.get(i)));
        }
        sb.append("],");
        sb.append("\"offsets\":[");
        for (int i = 0; i < node.offsets.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(node.offsets.get(i));
        }
        sb.append("],");
        sb.append("\"children\":[");
        for (int i = 0; i < node.children.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(nodeToJson(node.children.get(i)));
        }
        sb.append("]}");
        return sb.toString();
    }

    private static final class Node {
        final int id;
        final boolean leaf;
        final List<String> keys = new ArrayList<>();
        final List<Long> offsets = new ArrayList<>();
        final List<Node> children = new ArrayList<>();

        Node(int id, boolean leaf) {
            this.id = id;
            this.leaf = leaf;
        }
    }
}
