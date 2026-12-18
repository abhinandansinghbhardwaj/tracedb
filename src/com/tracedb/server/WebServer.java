package com.tracedb.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tracedb.bench.Benchmark;
import com.tracedb.concurrency.Transaction;
import com.tracedb.concurrency.TransactionManager;
import com.tracedb.engine.JsonUtil;
import com.tracedb.engine.TraceDBEngine;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Zero-dependency embedded HTTP server exposing TraceDB's REST API
 * and serving the Live Visual Debugger web UI from ./web/.
 */
public class WebServer {

    private final TraceDBEngine engine;
    private final int port;
    private final Path webRoot;

    public WebServer(TraceDBEngine engine, int port, String webRootDir) {
        this.engine = engine;
        this.port = port;
        this.webRoot = Path.of(webRootDir).toAbsolutePath().normalize();
    }

    public void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(8));

        // Engine State & KV API
        server.createContext("/api/state", this::handleState);
        server.createContext("/api/set", this::handleSet);
        server.createContext("/api/get", this::handleGet);
        server.createContext("/api/delete", this::handleDelete);
        server.createContext("/api/range", this::handleRange);
        server.createContext("/api/compact", this::handleCompact);
        server.createContext("/api/seed", this::handleSeed);
        server.createContext("/api/reset", this::handleReset);
        server.createContext("/api/benchmark", this::handleBenchmark);

        // ACID / MVCC / Deadlock Transaction API
        server.createContext("/api/tx/begin", this::handleTxBegin);
        server.createContext("/api/tx/set", this::handleTxSet);
        server.createContext("/api/tx/get", this::handleTxGet);
        server.createContext("/api/tx/delete", this::handleTxDelete);
        server.createContext("/api/tx/commit", this::handleTxCommit);
        server.createContext("/api/tx/rollback", this::handleTxRollback);

        // Static Visual Debugger UI
        server.createContext("/", this::handleStatic);

        server.start();
        System.out.println("==========================================================");
        System.out.println("  TraceDB Live Visual Debugger running!");
        System.out.println("  Open in your browser: http://localhost:" + port);
        System.out.println("  Press Ctrl + C to stop.");
        System.out.println("==========================================================");
    }

    private void handleState(HttpExchange ex) throws IOException {
        try {
            sendJson(ex, 200, engine.getStateJson());
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleSet(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            String key = body.get("key");
            String value = body.get("value");
            long offset = engine.set(key, value);
            sendJson(ex, 200, "{\"ok\":true,\"offset\":" + offset + "}");
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleGet(HttpExchange ex) throws IOException {
        try {
            Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
            String key = params.get("key");
            long t0 = System.nanoTime();
            Long offset = engine.getBTree().get(key);
            String value = engine.get(key);
            long elapsedUs = Math.max(1L, (System.nanoTime() - t0) / 1000L);

            sendJson(ex, 200, "{"
                    + "\"found\":" + (value != null) + ","
                    + "\"key\":" + JsonUtil.quote(key) + ","
                    + "\"value\":" + JsonUtil.quote(value) + ","
                    + "\"offset\":" + (offset == null ? -1 : offset) + ","
                    + "\"latencyUs\":" + elapsedUs
                    + "}");
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleDelete(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            boolean deleted = engine.delete(body.get("key"));
            sendJson(ex, 200, "{\"ok\":true,\"deleted\":" + deleted + "}");
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleRange(HttpExchange ex) throws IOException {
        try {
            Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
            String start = params.getOrDefault("start", "");
            String end = params.getOrDefault("end", "\uffff");
            List<Map.Entry<String, String>> items = engine.range(start, end);
            StringBuilder sb = new StringBuilder("{\"items\":[");
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("{\"key\":").append(JsonUtil.quote(items.get(i).getKey()))
                  .append(",\"value\":").append(JsonUtil.quote(items.get(i).getValue())).append("}");
            }
            sb.append("]}");
            sendJson(ex, 200, sb.toString());
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleCompact(HttpExchange ex) throws IOException {
        try {
            long reclaimed = engine.compact();
            sendJson(ex, 200, "{\"ok\":true,\"reclaimedBytes\":" + reclaimed + "}");
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleSeed(HttpExchange ex) throws IOException {
        try {
            engine.seedDemoData();
            sendJson(ex, 200, "{\"ok\":true}");
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleReset(HttpExchange ex) throws IOException {
        try {
            engine.reset();
            sendJson(ex, 200, "{\"ok\":true}");
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleBenchmark(HttpExchange ex) throws IOException {
        try {
            Benchmark.Result result = Benchmark.run(20000, 1000);
            sendJson(ex, 200, result.toJson());
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleTxBegin(HttpExchange ex) throws IOException {
        try {
            Transaction tx = engine.beginTransaction();
            sendJson(ex, 200, tx.toJson());
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleTxSet(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            long txId = Long.parseLong(body.get("txId"));
            TransactionManager.OpResult res = engine.txSet(txId, body.get("key"), body.get("value"));
            sendJson(ex, 200, res.toJson());
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleTxGet(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            long txId = Long.parseLong(body.get("txId"));
            TransactionManager.OpResult res = engine.txGet(txId, body.get("key"));
            sendJson(ex, 200, res.toJson());
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleTxDelete(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            long txId = Long.parseLong(body.get("txId"));
            TransactionManager.OpResult res = engine.txDelete(txId, body.get("key"));
            sendJson(ex, 200, res.toJson());
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleTxCommit(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            long txId = Long.parseLong(body.get("txId"));
            TransactionManager.OpResult res = engine.commitTransaction(txId);
            sendJson(ex, 200, res.toJson());
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleTxRollback(HttpExchange ex) throws IOException {
        try {
            Map<String, String> body = JsonUtil.parseFlatJson(readBody(ex));
            long txId = Long.parseLong(body.get("txId"));
            TransactionManager.OpResult res = engine.rollbackTransaction(txId);
            sendJson(ex, 200, res.toJson());
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        String reqPath = ex.getRequestURI().getPath();
        if (reqPath == null || "/".equals(reqPath)) {
            reqPath = "/index.html";
        }
        Path file = webRoot.resolve(reqPath.substring(1)).normalize();
        if (!file.startsWith(webRoot) || !Files.exists(file) || Files.isDirectory(file)) {
            byte[] notFound = "404 Not Found".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            ex.sendResponseHeaders(404, notFound.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(notFound);
            }
            return;
        }

        String contentType = guessContentType(file.toString());
        byte[] content = Files.readAllBytes(file);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(200, content.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(content);
        }
    }

    private static String guessContentType(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".css"))  return "text/css; charset=utf-8";
        if (name.endsWith(".js"))   return "application/javascript; charset=utf-8";
        if (name.endsWith(".svg"))  return "image/svg+xml";
        if (name.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream is = ex.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return map;
        }
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendError(HttpExchange ex, int status, String msg) throws IOException {
        String safe = msg == null ? "Unexpected error" : msg;
        sendJson(ex, status, "{\"ok\":false,\"error\":" + JsonUtil.quote(safe) + "}");
    }
}
