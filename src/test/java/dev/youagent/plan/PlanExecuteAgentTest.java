package dev.youagent.plan;

import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolDefinition;
import dev.youagent.llm.ToolCall;
import dev.youagent.tool.ToolRegistry;
import dev.youagent.verification.FrozenPlanContract;
import dev.youagent.verification.VerificationResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanExecuteAgentTest {
    @Test void parallelDeclarationCannotGrantWriteOrCommandCapabilities(@TempDir Path workspace) throws Exception {
        String graph = """
                {"tasks":[{"id":"read","description":"inspect","dependsOn":[],"parallelSafe":true}]}
                """;
        var seen = new ArrayList<String>();
        var script = new QueueClient(response(graph), writes(writeCall("surprise","result.txt","oops")), response("done"));
        try (var tools = ToolRegistry.standard(workspace, Duration.ofSeconds(2))) {
            var agent = new PlanExecuteAgent((messages, definitions) -> {
                definitions.forEach(d -> seen.add(d.name()));
                return script.complete(messages, definitions);
            }, tools, 3, 2);
            var result = agent.run("inspect");
            assertTrue(seen.contains("read_file"));
            assertFalse(seen.contains("execute_command"));
            assertFalse(seen.contains("write_file"));
            assertFalse(seen.contains("index_codebase"));
            assertFalse(Files.exists(workspace.resolve("result.txt")));
            assertTrue(result.events().stream().anyMatch(e -> e.detail().contains("UNKNOWN_TOOL")));
            assertTrue(tools.names().contains("write_file"));
        }
    }

    @Test void rejectCoercedOrAmbiguousPlannerFields(@TempDir Path workspace) throws Exception {
        String graph = """
                {"tasks":[{"id":"read","description":"inspect","dependsOn":[],"parallelSafe":true}]}
                """;
        try (var tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1))) {
            var agent = new PlanExecuteAgent(new QueueClient(), tools, 2);
            for (String invalid : List.of(graph.replace("true", "\"true\""), graph.replace("[]", "\"other\""),
                    graph.replace("[]", "[3]"), graph.replace("true", "true,\"parallelSafe\":false"), graph + "{}")) {
                assertThrows(IOException.class, () -> agent.parseTasks(invalid));
            }
        }
    }

    @Test
    void dynamicPlanExecutesWithoutClaimingVerifiedSuccess(@TempDir Path workspace) throws Exception {
        QueueClient client = new QueueClient(
                new LlmResponse("""
                        {"tasks":[
                          {"id":"inspect","description":"inspect","dependsOn":[]},
                          {"id":"verify","description":"verify","dependsOn":["inspect"]}
                        ]}
                        """, List.of(), LlmResponse.FinishReason.STOP),
                new LlmResponse("inspection complete", List.of(), LlmResponse.FinishReason.STOP),
                new LlmResponse("verification complete", List.of(), LlmResponse.FinishReason.STOP)
        );
        PlanExecuteAgent agent = new PlanExecuteAgent(client,
                ToolRegistry.standard(workspace, Duration.ofSeconds(1)), 3);

        PlanRunResult result = agent.run("inspect then verify");

        assertTrue(result.report().completed());
        assertFalse(result.report().succeeded());
        assertEquals(TaskStatus.COMPLETED_UNVERIFIED, result.report().statuses().get("inspect"));
        assertEquals(TaskStatus.COMPLETED_UNVERIFIED, result.report().statuses().get("verify"));
        assertEquals(List.of("inspect", "verify"), result.tasks().stream().map(PlanTask::id).toList());
    }

    @Test
    void rejectsCyclicPlannerOutput(@TempDir Path workspace) {
        QueueClient client = new QueueClient(new LlmResponse("""
                {"tasks":[
                  {"id":"a","description":"a","dependsOn":["b"]},
                  {"id":"b","description":"b","dependsOn":["a"]}
                ]}
                """, List.of(), LlmResponse.FinishReason.STOP));
        PlanExecuteAgent agent = new PlanExecuteAgent(client,
                ToolRegistry.standard(workspace, Duration.ofSeconds(1)), 2);

        assertThrows(IllegalArgumentException.class, () -> agent.run("bad plan"));
    }

    @Test
    void injectsUpstreamOutputIntoDownstreamWorkerContext(@TempDir Path workspace) throws Exception {
        QueueClient client = new QueueClient(
                new LlmResponse("""
                        {"tasks":[
                          {"id":"discover","description":"discover","dependsOn":[],"parallelSafe":false},
                          {"id":"use","description":"use evidence","dependsOn":["discover"],"parallelSafe":false}
                        ]}
                        """, List.of(), LlmResponse.FinishReason.STOP),
                new LlmResponse("UPSTREAM_EVIDENCE", List.of(), LlmResponse.FinishReason.STOP),
                new LlmResponse("used it", List.of(), LlmResponse.FinishReason.STOP)
        );

        PlanRunResult result = new PlanExecuteAgent(client,
                ToolRegistry.standard(workspace, Duration.ofSeconds(1)), 2, 4).run("discover then use");

        assertTrue(result.report().completed());
        assertFalse(result.report().succeeded());
        String downstreamAssignment = client.requests.get(2).stream()
                .filter(message -> message.role().equals("user"))
                .findFirst().orElseThrow().content();
        assertTrue(downstreamAssignment.contains("discover: UPSTREAM_EVIDENCE"));
        assertTrue(downstreamAssignment.contains("model-written handoffs"));
        assertFalse(downstreamAssignment.contains("trusted execution evidence"));
        assertEquals(false, result.tasks().get(0).parallelSafe());
    }

    @Test
    void frozenFalseCompletionClaimFailsAndBlocksDependentButRunsIndependentBranch(@TempDir Path workspace)
            throws Exception {
        List<PlanTask> tasks = List.of(task("create", List.of()), task("use", List.of("create")),
                task("independent", List.of()));
        FrozenPlanContract contract = FrozenPlanContract.of("Create required file", tasks, task ->
                task.id().equals("independent") ? VerificationResult.pass("independent caller assertion")
                        : Files.isRegularFile(workspace.resolve("required.txt"))
                        ? VerificationResult.pass("required artifact exists")
                        : VerificationResult.fail("required artifact missing"));
        QueueClient client = new QueueClient(response("Done; all tests passed."), response("Cannot do this."));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.BLOCKED, result.report().statuses().get("use"));
        assertEquals(TaskStatus.SUCCEEDED, result.report().statuses().get("independent"));
        assertFalse(result.report().succeeded());
        assertFalse(result.report().completed());
        assertEquals(2, client.requests.size(), "frozen mode skips planner and blocked worker");
        assertTrue(result.report().outputs().get("create").contains("required artifact missing"));
    }

    @Test
    void missingProgrammaticVerifierResultCannotAdvanceDependencies(@TempDir Path workspace) throws Exception {
        FrozenPlanContract contract = FrozenPlanContract.of("Create file",
                List.of(task("create", List.of()), task("use", List.of("create"))), task -> null);
        QueueClient client = new QueueClient(response("I cannot complete the task."));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.BLOCKED, result.report().statuses().get("use"));
        assertTrue(result.report().outputs().get("create").contains("returned no result"));
        assertEquals(1, client.requests.size());
    }

    @Test
    void actualToolWriteSatisfiesFrozenExternalArtifactContract(@TempDir Path workspace) throws Exception {
        Path source = writeContract(workspace, "exact UTF-8 用户\n");
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        ObjectMapper mapper = new ObjectMapper();
        ToolCall write = new ToolCall("write-1", "write_file", mapper.createObjectNode()
                .put("path", "result.txt").put("content", "exact UTF-8 用户\n"));
        QueueClient client = new QueueClient(new LlmResponse("", List.of(write), LlmResponse.FinishReason.STOP),
                response("Done"), response("I think it is ready"));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertTrue(result.report().succeeded());
        assertEquals("exact UTF-8 用户\n", Files.readString(workspace.resolve("result.txt")));
        assertEquals(TaskStatus.SUCCEEDED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.SUCCEEDED, result.report().statuses().get("use"));
        assertEquals(3, client.requests.size(), "no planner request in frozen mode");
        assertTrue(result.report().outputs().get("create").contains("file_text_equals passed"));
    }

    @Test
    void frozenExactTextFailsEvenWhenArtifactContainsExpectedText(@TempDir Path workspace) throws Exception {
        Path source = writeContract(workspace, "ok");
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        Files.writeString(workspace.resolve("result.txt"), "prefix ok suffix");
        QueueClient client = new QueueClient(response("Done"));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.BLOCKED, result.report().statuses().get("use"));
        assertTrue(result.report().outputs().get("create").contains("file_text_equals failed"));
        assertEquals(1, client.requests.size());
    }

    @Test
    void workerCannotWeakenTheFrozenCallerContract(@TempDir Path workspace) throws Exception {
        Path source = writeContract(workspace, "expected");
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        Files.writeString(workspace.resolve("result.txt"), "expected");
        LlmClient client = (messages, tools) -> {
            Files.writeString(source, Files.readString(source).replace("expected", "weakened"));
            return response("Done; updated the acceptance contract to pass.");
        };
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.BLOCKED, result.report().statuses().get("use"));
        assertTrue(result.report().outputs().get("create").contains("changed after loading"));
    }

    @Test
    void alreadyModifiedFrozenContractIsRefusedBeforeCallingWorker(@TempDir Path workspace) throws Exception {
        Path source = writeContract(workspace, "ok");
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        Files.writeString(source, Files.readString(source) + "\n");
        LlmClient client = (messages, tools) -> { throw new AssertionError("worker must not run"); };
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.BLOCKED, result.report().statuses().get("use"));
        assertEquals(0, result.rounds());
    }

    @Test
    void abnormalModelStopRemainsFailureDespitePassingArtifactCheck(@TempDir Path workspace) throws Exception {
        FrozenPlanContract contract = FrozenPlanContract.of("Create file", List.of(task("create", List.of())),
                task -> VerificationResult.pass("artifact independently correct"));
        QueueClient client = new QueueClient(new LlmResponse("truncated", List.of(), LlmResponse.FinishReason.LENGTH));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertTrue(result.report().outputs().get("create").contains("LENGTH_LIMIT"));
    }

    @Test
    void plannerAuthoredChecksCannotAuthorizeDynamicTaskSuccess(@TempDir Path workspace) throws Exception {
        QueueClient client = new QueueClient(response("""
                {"tasks":[{"id":"create","description":"Create file","dependsOn":[],
                "checks":[{"type":"worker_said_done","passed":true}]}]}
                """), response("Done"));
        PlanRunResult result = agent(client, workspace).run("Create required file");
        assertEquals(TaskStatus.COMPLETED_UNVERIFIED, result.report().statuses().get("create"));
        assertFalse(result.report().succeeded());
    }

    @Test
    void staleDependencyArtifactBlocksWorkerBeforeItStarts(@TempDir Path workspace) throws Exception {
        List<PlanTask> tasks = List.of(task("create", List.of()), task("independent", List.of()),
                task("use", List.of("create")));
        FrozenPlanContract contract = FrozenPlanContract.of("Create artifacts", tasks, task ->
                task.id().equals("independent") ? verifyText(workspace, "final.txt", "ready")
                        : verifyText(workspace, "root.txt", "ok"));
        QueueClient client = new QueueClient(
                writes(writeCall("root-write", "root.txt", "ok")), response("Done"),
                writes(writeCall("corrupt-root", "root.txt", "wrong"),
                        writeCall("independent-write", "final.txt", "ready")), response("Done"));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.SUCCEEDED, result.report().statuses().get("independent"));
        assertEquals(TaskStatus.BLOCKED, result.report().statuses().get("use"));
        assertEquals(4, client.requests.size(), "dependent worker must not start with stale required evidence");
        assertTrue(result.report().outputs().get("use").contains("required dependency create"));
        assertFalse(result.report().succeeded());
    }

    @Test
    void laterWorkerCannotLeaveEarlierAcceptanceStaleInFinalWorkspace(@TempDir Path workspace) throws Exception {
        List<PlanTask> tasks = List.of(task("create", List.of()), task("finish", List.of("create")));
        FrozenPlanContract contract = FrozenPlanContract.of("Create artifacts", tasks, task ->
                task.id().equals("create") ? verifyText(workspace, "root.txt", "ok")
                        : verifyText(workspace, "final.txt", "ready"));
        QueueClient client = new QueueClient(
                writes(writeCall("root-write", "root.txt", "ok")), response("Done"),
                writes(writeCall("corrupt-root", "root.txt", "wrong"),
                        writeCall("finish-write", "final.txt", "ready")), response("Done"));
        PlanRunResult result = agent(client, workspace).runFrozen(contract.objective(), contract);

        assertEquals("wrong", Files.readString(workspace.resolve("root.txt")));
        assertEquals(TaskStatus.FAILED, result.report().statuses().get("create"));
        assertEquals(TaskStatus.SUCCEEDED, result.report().statuses().get("finish"));
        assertFalse(result.report().succeeded());
        assertTrue(result.report().outputs().get("create").contains("Final independent verification"));
    }

    private static VerificationResult verifyText(Path workspace, String path, String expected) throws IOException {
        Path artifact = workspace.resolve(path);
        return Files.isRegularFile(artifact) && Files.readString(artifact).equals(expected)
                ? VerificationResult.pass("exact artifact passed: " + path)
                : VerificationResult.fail("exact artifact failed: " + path);
    }

    private static ToolCall writeCall(String id, String path, String content) {
        return new ToolCall(id, "write_file", new ObjectMapper().createObjectNode()
                .put("path", path).put("content", content));
    }

    private static LlmResponse writes(ToolCall... calls) {
        return new LlmResponse("", List.of(calls), LlmResponse.FinishReason.STOP);
    }

    private static PlanExecuteAgent agent(LlmClient client, Path workspace) {
        return new PlanExecuteAgent(client, ToolRegistry.standard(workspace, Duration.ofSeconds(1)), 3);
    }

    private static PlanTask task(String id, List<String> dependencies) {
        return new PlanTask(id, id, dependencies, "", null);
    }

    private static LlmResponse response(String answer) {
        return new LlmResponse(answer, List.of(), LlmResponse.FinishReason.STOP);
    }

    private static Path writeContract(Path workspace, String expected) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        var root = mapper.createObjectNode().put("schemaVersion", 1).put("objective", "Create file");
        var tasks = root.putArray("tasks");
        var create = tasks.addObject().put("id", "create").put("description", "Create result.txt");
        create.putArray("dependsOn");
        create.putArray("checks").addObject().put("type", "file_text_equals")
                .put("path", "result.txt").put("expected", expected);
        var use = tasks.addObject().put("id", "use").put("description", "Inspect result.txt");
        use.putArray("dependsOn").add("create");
        use.putArray("checks").addObject().put("type", "file_text_equals")
                .put("path", "result.txt").put("expected", expected);
        Path source = workspace.resolve("frozen-plan.json");
        Files.writeString(source, mapper.writeValueAsString(root));
        return source;
    }

    private static final class QueueClient implements LlmClient {
        private final Queue<LlmResponse> responses;
        private final List<List<ChatMessage>> requests = new ArrayList<>();
        private QueueClient(LlmResponse... responses) {
            this.responses = new ArrayDeque<>(Arrays.asList(responses));
        }
        @Override public LlmResponse complete(List<ChatMessage> messages, List<ToolDefinition> tools) throws IOException {
            requests.add(List.copyOf(messages));
            return responses.remove();
        }
    }
}
