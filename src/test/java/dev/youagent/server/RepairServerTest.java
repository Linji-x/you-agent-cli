package dev.youagent.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.repair.RepairRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RepairServerTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String DEMO = "{\"task\":\"short-year\",\"mode\":\"DEMO\",\"seed\":101}";
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).build();
    final CountDownLatch inModel = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    RunStore store;
    RunService service;
    RepairServer server;
    URI root;

    @BeforeEach void start(@TempDir Path temp) throws Exception {
        store = new RunStore(temp.resolve("test.db"), 2);
        service = new RunService(store, 1, req -> {
            inModel.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) throw new IOException("test timeout");
            } catch (InterruptedException problem) {
                Thread.currentThread().interrupt();
                throw new IOException(problem);
            }
            return RepairRunner.Proposal.scripted("width == 2");
        });
        server = new RepairServer(service, 0);
        root = URI.create("http://127.0.0.1:" + server.port());
    }

    @AfterEach void stop() throws Exception {
        release.countDown();
        server.close();
        service.close();
        store.close();
    }

    @Test void idempotentSubmissionLiveSseAndLastEventIdResumeAtTheSameTerminalResult() throws Exception {
        var accepted = send(post("submit", DEMO));
        assertEquals(202, accepted.statusCode());
        var path = accepted.headers().firstValue("Location").orElseThrow();
        assertEquals(200, send(post("submit", DEMO)).statusCode());
        assertEquals(409, send(post("submit", DEMO.replace("DEMO", "CLAIM"))).statusCode());
        var stream = send(request(path + "/stream"));
        assertEquals(200, stream.statusCode());
        assertTrue(stream.body().startsWith("id: 1\n"));
        assertTrue(stream.body().contains("\"type\":\"ACCEPTED\""));
        var run = get(path);
        assertTrue(run.at("/result/accepted").asBoolean());
        assertEquals(2, run.at("/result/attempts").size());
        assertEquals("ACCEPTED", run.path("state").asText());
        var resume = send(request(path + "/stream").header("Last-Event-ID", "2"));
        assertTrue(resume.body().startsWith("id: 3\n"));
        assertEquals(run.path("revision").asInt() - 2, get(path + "/events?after=2").size());
        assertEquals(400, send(request(path + "/events?after=100")).statusCode());
        assertEquals(1, get("/api/runs").size());
        assertEquals("ACCEPTED", JSON.readTree(send(request(path).DELETE()).body()).path("state").asText());
    }

    @Test void saturationDoesNotReserveTheKeyAndLateInferenceCannotOverrideACancel() throws Exception {
        var one = send(post("one", DEMO.replace("DEMO", "LOCAL")));
        var path = one.headers().firstValue("Location").orElseThrow();
        assertTrue(inModel.await(10, TimeUnit.SECONDS));
        assertEquals(202, send(post("two", DEMO)).statusCode());
        assertEquals(200, send(post("two", DEMO)).statusCode());
        var rejected = send(post("three", DEMO));
        assertEquals(429, rejected.statusCode());
        assertEquals("1", rejected.headers().firstValue("Retry-After").orElseThrow());
        assertEquals(2, get("/api/runs").size());
        assertEquals("CANCELLED", JSON.readTree(send(request(path).DELETE()).body()).path("state").asText());
        assertEquals(202, send(post("three", DEMO)).statusCode());
        release.countDown();
        var last = get("/api/runs").get(0);
        assertTrue(send(request("/api/runs/" + last.path("id").asText() + "/stream")).body().contains("ACCEPTED"));
        assertEquals("CANCELLED", get(path).path("state").asText());
        assertTrue(get(path).path("result").isNull());
    }

    @Test void onlyLocalTypedRequestsAreAcceptedAndGradingInputsStayOutOfCatalog() throws Exception {
        assertEquals(403, send(post("x", DEMO).header("Origin", "https://example.com")).statusCode());
        assertEquals(415, send(request("/api/runs").POST(HttpRequest.BodyPublishers.ofString(DEMO))).statusCode());
        assertEquals(413, send(post("x", "x".repeat(2049))).statusCode());
        for (String invalid : List.of(DEMO + "{}", DEMO.replace("101", "99"), DEMO.replace("101", "\"101\""),
                DEMO.replace("short-year", "../task"), DEMO.replace("DEMO", "UNKNOWN"),
                DEMO.replace("}", ",\"seed\":101}"), DEMO.replace("}", ",\"command\":\"any\"}"))) {
            assertEquals(400, send(post("x", invalid)).statusCode(), invalid);
        }
        assertEquals(400, send(post("spaces forbidden", DEMO)).statusCode());
        assertEquals(404, send(request("/api/runs/00000000-0000-0000-0000-000000000000")).statusCode());
        var list = get("/api/catalog");
        assertEquals(12, list.path("tasks").size());
        assertFalse(list.toString().contains("heldOut"));
        assertTrue(get("/api/runs").isEmpty());
    }

    @Test void claimAndOverfitAreBothRejectedForDifferentReasons() throws Exception {
        for (String mode : List.of("CLAIM", "OVERFIT")) {
            String path = send(post(mode, DEMO.replace("DEMO", mode))).headers().firstValue("Location").orElseThrow();
            assertTrue(send(request(path + "/stream")).body().contains("REJECTED"));
            var result = get(path).path("result");
            assertEquals(mode.equals("CLAIM"), result.path("last").isNull());
            if (mode.equals("OVERFIT")) assertTrue(result.path("last").path("detail").asText().contains("[3]"));
        }
    }

    @Test void historicalPatchCanPassEveryFrozenCheckAndFailBoundaryAudit() throws Exception {
        var body = DEMO.replace("short-year", "page-range").replace("DEMO", "REPLAY");
        String path = send(post("replay", body)).headers().firstValue("Location").orElseThrow();
        assertTrue(send(request(path + "/stream")).body().contains("REJECTED"));
        var result = get(path).path("result");
        assertEquals(15, result.at("/last/passed").asInt());
        assertEquals(3375, result.at("/audit/checked").asInt());
        assertEquals(41, result.at("/audit/failures").asInt());
        assertFalse(result.path("accepted").asBoolean());
        assertEquals(1, inModel.getCount());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(root.resolve(path)).timeout(Duration.ofSeconds(25));
    }
    private HttpRequest.Builder post(String key, String payload) {
        return request("/api/runs").header("Idempotency-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload));
    }
    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode get(String path) throws Exception {
        var response = send(request(path));
        assertEquals(200, response.statusCode(), path);
        return JSON.readTree(response.body());
    }
}
