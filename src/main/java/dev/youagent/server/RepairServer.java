package dev.youagent.server;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.youagent.repair.LocalModel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.youagent.server.RunStore.*;

/** Local workstation UI. No shell, file uploads, user-selected workspaces, or provider settings over HTTP. */
public final class RepairServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Map<String, String> ASSETS = Map.of(
            "/", "index.html", "/app.js", "app.js", "/style.css", "style.css", "/mark.svg", "mark.svg");
    private final RunService service;
    private final HttpServer http;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(12, 12, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(48), new ThreadPoolExecutor.AbortPolicy());
    private final Semaphore streams = new Semaphore(5);
    private final AtomicBoolean stopped = new AtomicBoolean();

    public RepairServer(RunService service, int port) throws IOException {
        this.service = service;
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        http.setExecutor(executor);
        http.createContext("/", this::handle);
        http.start();
    }

    public int port() { return http.getAddress().getPort(); }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
            var request = exchange.getRequestHeaders();
            String host = request.getFirst("Host");
            String origin = request.getFirst("Origin");
            String suffix = port() == 80 ? "" : ":" + port();
            if (host == null || !Set.of("127.0.0.1" + suffix, "localhost" + suffix).contains(host)
                    || origin != null && !origin.equals("http://" + host)
                    || "cross-site".equals(request.getFirst("Sec-Fetch-Site"))) {
                error(exchange, 403, "Local requests only");
                return;
            }
            try {
                route(exchange);
            } catch (Missing missing) { error(exchange, 404, "Unknown run"); }
            catch (Conflict conflict) { error(exchange, 409, "Idempotency-Key refers to another request"); }
            catch (Busy busy) {
                headers.set("Retry-After", "1");
                error(exchange, 429, "Capacity reached. Retry with the same key.");
            } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException bad) {
                error(exchange, 400, "Invalid task, mode, seed, key or cursor");
            } catch (SQLException | RuntimeException failure) {
                if (exchange.getResponseCode() < 0) error(exchange, 500, "Local storage or service error");
            }
        }
    }

    private void route(HttpExchange ex) throws IOException, SQLException {
        String path = ex.getRequestURI().getRawPath();
        String method = ex.getRequestMethod();
        boolean get = method.equals("GET");
        if (get && ASSETS.containsKey(path)) {
            String resource = ASSETS.get(path);
            try (var stream = RepairServer.class.getResourceAsStream("/web/" + resource)) {
                if (stream == null) { error(ex, 404, "Asset missing"); return; }
                send(ex, 200, path.endsWith("js") ? "text/javascript" : path.endsWith("css") ? "text/css"
                                : path.endsWith("svg") ? "image/svg+xml" : "text/html",
                        stream.readAllBytes());
            }
        } else if (get && path.equals("/api/catalog")) json(ex, 200, service.catalog());
        else if (get && path.equals("/api/runs")) json(ex, 200, service.recent());
        else if (method.equals("POST") && path.equals("/api/runs")) submit(ex);
        else if (path.matches("/api/runs/[0-9a-f-]{36}(/(events|stream))?")) {
            String id = path.split("/")[3];
            if (get && path.endsWith("/events")) json(ex, 200, service.events(id, cursor(ex)));
            else if (get && path.endsWith("/stream")) stream(ex, id, cursor(ex));
            else if (path.endsWith(id) && get) json(ex, 200, service.get(id));
            else if (path.endsWith(id) && method.equals("DELETE")) json(ex, 200, service.cancel(id));
            else error(ex, 405, "Method not allowed");
        } else error(ex, 404, "Unknown route");
    }

    private void submit(HttpExchange ex) throws IOException, SQLException {
        var headers = ex.getRequestHeaders();
        String contentType = headers.getFirst("Content-Type");
        if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
            error(ex, 415, "JSON required"); return;
        }
        byte[] body = ex.getRequestBody().readNBytes(2049);
        if (body.length > 2048) { error(ex, 413, "Body exceeds 2 KiB"); return; }
        var node = JSON.readTree(body);
        if (node == null || !node.path("task").isTextual() || !node.path("mode").isTextual()
                || !node.path("seed").isInt() || headers.get("Idempotency-Key") == null
                || headers.get("Idempotency-Key").size() != 1) throw new IllegalArgumentException();
        var admission = service.submit(headers.getFirst("Idempotency-Key"), JSON.treeToValue(node, Spec.class));
        ex.getResponseHeaders().set("Location", "/api/runs/" + admission.run().id());
        json(ex, admission.created() ? 202 : 200, admission.run());
    }

    private static long cursor(HttpExchange ex) {
        String last = ex.getRequestHeaders().getFirst("Last-Event-ID");
        String query = ex.getRequestURI().getRawQuery();
        if (last != null) return Long.parseLong(last);
        if (query == null) return 0;
        if (!query.matches("after=[0-9]{1,18}")) throw new IllegalArgumentException();
        return Long.parseLong(query.substring(6));
    }

    private void stream(HttpExchange ex, String id, long cursor) throws SQLException, IOException {
        if (!streams.tryAcquire()) throw new Busy();
        try {
            var batch = service.events(id, cursor);
            ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            ex.sendResponseHeaders(200, 0);
            var out = ex.getResponseBody();
            long heartbeat = 0;
            while (!stopped.get()) {
                for (var event : batch) {
                    cursor = event.seq();
                    String frame = "id: " + cursor + "\ndata: " + JSON.writeValueAsString(event) + "\n\n";
                    out.write(frame.getBytes(StandardCharsets.UTF_8));
                }
                if (System.nanoTime() - heartbeat >= TimeUnit.SECONDS.toNanos(10)) {
                    out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    heartbeat = System.nanoTime();
                }
                out.flush();
                var run = service.get(id);
                if (run.state().terminal() && cursor == run.revision()) break;
                if (cursor == run.revision()) Thread.sleep(150);
                batch = service.events(id, cursor);
            }
        } catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
        finally { streams.release(); }
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        send(ex, status, "application/json", JSON.writeValueAsBytes(body));
    }

    private static void error(HttpExchange ex, int status, String message) throws IOException {
        json(ex, status, Map.of("error", message));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    @Override public void close() {
        if (stopped.compareAndSet(false, true)) {
            http.stop(0);
            executor.shutdownNow();
        }
    }

    public static void launch(Path workspace, int port, Path model) throws Exception {
        try (var store = new RunStore(workspace.resolve(".you-agent/repair.db"), 12);
             var local = model == null ? null : new LocalModel(workspace.resolve("scripts/guard_model.py"), model);
             var service = new RunService(store, local == null ? 2 : 1, local);
             var server = new RepairServer(service, port)) {
            var shutdown = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                shutdown.countDown();
                try { finished.await(7, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }, "repair-shutdown"));
            System.out.println("You Agent | http://127.0.0.1:" + server.port() + " | Ctrl+C to stop");
            try { shutdown.await(); }
            finally {
                server.close();
                service.close();
                finished.countDown();
            }
        }
    }
}
