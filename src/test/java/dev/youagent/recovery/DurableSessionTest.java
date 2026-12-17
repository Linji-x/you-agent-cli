package dev.youagent.recovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.youagent.agent.AgentResult;
import dev.youagent.agent.ReActAgent;
import dev.youagent.demo.RecoveryDemoRunner;
import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolCall;
import dev.youagent.memory.ContextCompactor;
import dev.youagent.tool.ToolRegistry;
import dev.youagent.tool.Tool;
import dev.youagent.tool.ToolContext;
import dev.youagent.tool.ToolExecution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DurableSessionTest {
    private final ObjectMapper json = new ObjectMapper();
    private final RecoveryDemoRunner replay = new RecoveryDemoRunner();

    @Test
    void restartsAfterIntentBeforeEffectAndContinuesTheSavedBatch(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "write", DurableSession.FaultPoint.AFTER_INTENT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(0, result.resumeExitCode(), result.resumeOutput());
        assertEquals(0, result.reconstructedReceipts());
        assertEquals(2, result.receiptCount());
        assertEquals(2, result.modelRequests());
        assertEquals(2, result.session().roundsUsed());
        replay.verifyWorkspace(workspace);
    }

    @Test
    void restartsAfterWriteEffectAndReconstructsReceiptWithoutRepeatingTheWrite(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "write", DurableSession.FaultPoint.AFTER_EFFECT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(0, result.resumeExitCode(), result.resumeOutput());
        assertEquals(1, result.reconstructedReceipts());
        assertEquals(2, result.receiptCount());
        try (DurableSession session = DurableSession.open(workspace, result.sessionId())) {
            assertEquals(1, session.history().stream().filter(message -> "replace".equals(message.toolCallId())).count());
            assertEquals(1, session.receipts().stream().filter(receipt -> receipt.call().id().equals("replace")).count());
            assertEquals(RecoveryDemoRunner.TASK, session.task());
        }
        replay.verifyWorkspace(workspace);
    }

    @Test
    void restartsAfterReceiptAndDoesNotDuplicateTheHistoricalResult(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "write", DurableSession.FaultPoint.AFTER_RECEIPT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(0, result.resumeExitCode(), result.resumeOutput());
        assertEquals(0, result.reconstructedReceipts());
        assertEquals(2, result.receiptCount());
        replay.verifyWorkspace(workspace);
    }

    @Test
    void unknownExecutedCommandIsNotReplayedOrSentToTheModel(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "command", DurableSession.FaultPoint.AFTER_EFFECT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.OUTCOME_UNKNOWN, result.session().status());
        assertEquals(1, RecoveryDemoRunner.effectCount(workspace));
        assertEquals(1, result.modelRequests());
        assertEquals(0, result.receiptCount());
    }

    @Test
    void unknownCommandIntentBeforeEffectStillRequiresInvestigation(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "command", DurableSession.FaultPoint.AFTER_INTENT, 3);
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.OUTCOME_UNKNOWN, result.session().status());
        assertEquals(0, RecoveryDemoRunner.effectCount(workspace));
        assertEquals(1, result.modelRequests());
    }

    @Test
    void unknownEffectfulMcpFixtureIsNotReplayed(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "mcp", DurableSession.FaultPoint.AFTER_EFFECT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.OUTCOME_UNKNOWN, result.session().status());
        assertEquals(1, RecoveryDemoRunner.effectCount(workspace));
        assertEquals(1, result.modelRequests());
    }

    @Test
    void failedCommandReceiptAndUnknownStopStatusSurviveTheSameCrash(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "failed_command", DurableSession.FaultPoint.AFTER_RECEIPT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.OUTCOME_UNKNOWN, result.session().status());
        assertEquals(1, result.receiptCount());
        assertEquals(1, result.modelRequests());
        assertEquals(1, RecoveryDemoRunner.effectCount(workspace));
    }

    @Test
    void timedOutCommandEffectsAreNotReplayedAfterReceipt(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "timeout_command", DurableSession.FaultPoint.AFTER_RECEIPT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.OUTCOME_UNKNOWN, result.session().status());
        assertEquals(1, result.receiptCount());
        assertEquals(1, result.modelRequests());
        assertEquals(1, RecoveryDemoRunner.effectCount(workspace));
        try (DurableSession session = DurableSession.open(workspace, result.sessionId())) {
            assertEquals("TIMEOUT", session.receipts().get(0).result().errorCode());
        }
    }

    @Test
    void recoveredLengthBatchStopsAfterDrainingWithoutAnotherModelRequest(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "write_length", DurableSession.FaultPoint.AFTER_RECEIPT, 3);
        assertEquals(86, result.crashExitCode());
        assertEquals(1, result.resumeExitCode());
        assertEquals("LENGTH_LIMIT", result.session().exitReason());
        assertEquals(1, result.session().roundsUsed());
        assertEquals(1, result.modelRequests());
        assertEquals(2, result.receiptCount());
        replay.verifyWorkspace(workspace);
    }

    @Test
    void failedTerminalBatchMarksUnexecutedCallsSkipped(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "unknown_batch", DurableSession.FaultPoint.AFTER_RECEIPT, 5);
        assertEquals(1, result.resumeExitCode());
        assertEquals("REPEATED_FAILURE", result.session().exitReason());
        assertEquals(3, result.receiptCount());
        assertEquals(1, result.modelRequests());
        assertEquals(0, result.session().pendingCount());
        try (DurableSession session = DurableSession.open(workspace, result.sessionId())) {
            assertEquals(1, session.skippedCalls().size());
        }
    }

    @Test
    void sourceDriftStopsBeforeAnyModelOrToolContinuation(@TempDir Path workspace) throws Exception {
        var first = replay.startWorker(workspace, "write", DurableSession.FaultPoint.AFTER_EFFECT, 3);
        String id = sessionId(first);
        Files.writeString(workspace.resolve("other-source.txt"), "external edit");
        var result = replay.resumeCase(workspace, "write", id, first.exitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.RECOVERY_REQUIRED, result.session().status());
        assertEquals(1, result.modelRequests());
        assertEquals(0, result.receiptCount());
        assertFalse(Files.exists(workspace.resolve("task-marker.txt")));
    }

    @Test
    void driftAfterProvenSchemaRejectionIsRecoveryRequiredRatherThanUnknownEffects(@TempDir Path workspace) throws Exception {
        var first = replay.startWorker(workspace, "unknown_tool", DurableSession.FaultPoint.AFTER_INTENT, 3);
        Files.writeString(workspace.resolve("external.txt"), "drift");
        var result = replay.resumeCase(workspace, "unknown_tool", sessionId(first), first.exitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.RECOVERY_REQUIRED, result.session().status());
        assertEquals(1, result.modelRequests());
    }

    @Test
    void cancellationAfterRestartSkipsTheSavedBatchBeforeAnyToolRuns(@TempDir Path workspace) throws Exception {
        var first = replay.startWorker(workspace, "write", DurableSession.FaultPoint.AFTER_INTENT, 3);
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(5));
             DurableSession session = DurableSession.open(workspace, sessionId(first))) {
            AgentResult result = new ReActAgent((history, definitions) -> { throw new IOException("must not request"); },
                    tools, 3, RecoveryDemoRunner.PROMPT, () -> true).resume(session);
            assertEquals(AgentResult.ExitReason.CANCELLED, result.exitReason());
            assertEquals(2, session.skippedCalls().size());
            assertEquals(0, session.receipts().size());
            assertFalse(Files.exists(workspace.resolve("task-marker.txt")));
            assertTrue(Files.readString(workspace.resolve("Greeting.java")).contains("before"));
        }
    }

    @Test
    void partialWriteCannotBeMistakenForBeforeOrAfter(@TempDir Path workspace) throws Exception {
        var first = replay.startWorker(workspace, "write", DurableSession.FaultPoint.AFTER_EFFECT, 3);
        Files.writeString(workspace.resolve("Greeting.java"), "public final class Greeting { truncated");
        var result = replay.resumeCase(workspace, "write", sessionId(first), first.exitCode());
        assertEquals(3, result.resumeExitCode());
        assertEquals(DurableSession.Status.RECOVERY_REQUIRED, result.session().status());
        assertEquals(1, result.modelRequests());
        assertFalse(Files.exists(workspace.resolve("task-marker.txt")));
    }

    @Test
    void restartDoesNotResetOriginalRoundBudget(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "write", DurableSession.FaultPoint.AFTER_EFFECT, 1);
        assertEquals(1, result.resumeExitCode());
        assertEquals("MAX_ROUNDS", result.session().exitReason());
        assertEquals(1, result.session().maxRounds());
        assertEquals(1, result.session().roundsUsed());
        assertEquals(1, result.modelRequests());
        assertEquals(2, result.receiptCount());
        replay.verifyWorkspace(workspace);
    }

    @Test
    void restartDoesNotResetTheIdenticalFailureFuse(@TempDir Path workspace) throws Exception {
        var result = replay.runCase(workspace, "unknown_tool", DurableSession.FaultPoint.AFTER_RECEIPT, 5);
        assertEquals(86, result.crashExitCode());
        assertEquals(1, result.resumeExitCode());
        assertEquals("REPEATED_FAILURE", result.session().exitReason());
        assertEquals(3, result.session().roundsUsed());
        assertEquals(3, result.modelRequests());
        assertEquals(3, result.receiptCount());
    }

    @Test
    void changedBindingsStopBeforeModelRequests(@TempDir Path workspace) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "original", "prompt", 3, tools.definitions(), Map.of("model", "fixture"))) {
            LlmClient client = (history, definitions) -> { calls.incrementAndGet(); return new LlmResponse("done", List.of(), LlmResponse.FinishReason.STOP); };
            var blocked = assertThrows(RecoveryBlockedException.class, () -> new ReActAgent(client, tools, 4, "prompt").resume(session));
            assertEquals(DurableSession.Status.RECOVERY_REQUIRED, blocked.status());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void nonKeyRunParameterDriftAndCredentialFieldsAreRejected(@TempDir Path workspace) throws Exception {
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "original", "prompt", 3, tools.definitions(), Map.of("model", "fixture"))) {
            assertThrows(RecoveryBlockedException.class, () -> session.requireRunParameters(Map.of("model", "different")));
        }
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1))) {
            assertThrows(IOException.class, () -> DurableSession.create(workspace, "task", "prompt", 3, tools.definitions(), Map.of("apiKey", "not-a-real-key")));
        }
    }

    @Test
    void anInterruptedModelRequestConsumesItsOriginalBudgetSlot(@TempDir Path workspace) throws Exception {
        String id;
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "task", "prompt", 1, tools.definitions(), Map.of())) {
            id = session.id();
            session.beginRequest(1, session.history(), List.of());
        }
        AtomicInteger requests = new AtomicInteger();
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.open(workspace, id)) {
            AgentResult result = new ReActAgent((history, definitions) -> { requests.incrementAndGet(); throw new IOException("must not call"); }, tools, 1, "prompt").resume(session);
            assertEquals(AgentResult.ExitReason.MAX_ROUNDS, result.exitReason());
            assertEquals(1, result.rounds());
            assertEquals(0, requests.get());
        }
    }

    @Test
    void auditKeepsTheFullToolResultWhenModelContextIsTrimmed(@TempDir Path workspace) throws Exception {
        String original = "z".repeat(10000);
        Files.writeString(workspace.resolve("large.txt"), original);
        AtomicInteger requests = new AtomicInteger();
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "read the file", "prompt", 3, tools.definitions(), Map.of())) {
            LlmClient client = (history, definitions) -> {
                if (requests.incrementAndGet() == 1) return new LlmResponse("", List.of(new ToolCall("read", "read_file", json.createObjectNode().put("path", "large.txt"))), LlmResponse.FinishReason.TOOL_CALLS);
                assertTrue(history.stream().filter(message -> message.role().equals("tool")).allMatch(message -> message.content().length() < 1000));
                return new LlmResponse("read", List.of(), LlmResponse.FinishReason.STOP);
            };
            var compactor = new ContextCompactor(1000, 20, 2, 500, ContextCompactor::deterministicSummary);
            new ReActAgent(client, tools, 3, "prompt", () -> false, compactor).run("read the file", session);
            assertTrue(session.auditHistory().stream().anyMatch(message -> message.role().equals("tool") && message.content().equals(original)));
            assertTrue(session.history().stream().filter(message -> message.role().equals("tool")).allMatch(message -> message.content().length() < 1000));
        }
    }

    @Test
    void corruptedSnapshotAndConcurrentOwnerAreNotResumed(@TempDir Path workspace) throws Exception {
        String id;
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "task", "prompt", 3, tools.definitions(), Map.of())) {
            id = session.id();
            assertThrows(IOException.class, () -> DurableSession.open(workspace, id));
        }
        Path file = workspace.resolve(".you-agent/sessions/" + id + ".json");
        ObjectNode envelope = (ObjectNode) json.readTree(Files.readString(file));
        ((ObjectNode) envelope.path("data")).put("task", "tampered");
        Files.writeString(file, envelope.toString());
        assertThrows(IOException.class, () -> DurableSession.open(workspace, id));
    }

    @Test
    void deterministicWritesCannotEscapeOrOverwriteSessionState(@TempDir Path workspace) throws Exception {
        for (String path : List.of("../escape.txt", ".you-agent/sessions/evil.json")) {
            try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
                 DurableSession session = DurableSession.create(workspace, "write", "prompt", 3, tools.definitions(), Map.of())) {
                LlmClient client = (history, definitions) -> new LlmResponse("", List.of(new ToolCall("write", "write_file", json.createObjectNode().put("path", path).put("content", "bad"))), LlmResponse.FinishReason.TOOL_CALLS);
                AgentResult result = new ReActAgent(client, tools, 3, "prompt").run("write", session);
                assertEquals(AgentResult.ExitReason.REPEATED_FAILURE, result.exitReason());
                assertEquals(3, session.receipts().size());
                assertTrue(session.receipts().stream().noneMatch(receipt -> receipt.result().success()));
            }
        }
        assertFalse(Files.exists(workspace.resolve(".you-agent/sessions/evil.json")));
    }

    @Test
    void aKnownWritePredictionRejectionFeedsBackAndCanCorrectThePath(@TempDir Path workspace) throws Exception {
        Files.createDirectories(workspace.resolve("occupied"));
        AtomicInteger requests = new AtomicInteger();
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "write safely", "prompt", 4, tools.definitions(), Map.of())) {
            LlmClient client = (history, definitions) -> {
                int request = requests.incrementAndGet();
                if (request == 3) return new LlmResponse("corrected path", List.of(), LlmResponse.FinishReason.STOP);
                if (request == 2) assertTrue(history.stream().anyMatch(message -> message.role().equals("tool") && message.content().contains("INVALID_ARGUMENTS")));
                return new LlmResponse("", List.of(new ToolCall("write-" + request, "write_file",
                        json.createObjectNode().put("path", request == 1 ? "occupied" : "answer.txt").put("content", "safe"))), LlmResponse.FinishReason.TOOL_CALLS);
            };
            AgentResult result = new ReActAgent(client, tools, 4, "prompt").run("write safely", session);
            assertTrue(result.loopCompleted());
            assertEquals(3, requests.get());
            assertEquals(2, session.receipts().size());
            assertFalse(session.receipts().get(0).result().success());
            assertTrue(session.receipts().get(1).result().success());
            assertEquals("safe", Files.readString(workspace.resolve("answer.txt")));
            assertTrue(Files.isDirectory(workspace.resolve("occupied")));
        }
    }

    @Test
    void aSuccessfulWriteClaimNeedsExactAfterArtifacts(@TempDir Path workspace) throws Exception {
        Files.writeString(workspace.resolve("answer.txt"), "before");
        ToolRegistry tools = singleTool(workspace, "write_file", (arguments, context) -> ToolExecution.success("claimed write"));
        try (tools; DurableSession session = DurableSession.create(workspace, "write", "prompt", 3, tools.definitions(), Map.of())) {
            LlmClient client = (history, definitions) -> new LlmResponse("", List.of(new ToolCall("write", "write_file",
                    json.createObjectNode().put("path", "answer.txt").put("content", "after"))), LlmResponse.FinishReason.TOOL_CALLS);
            var blocked = assertThrows(RecoveryBlockedException.class, () -> new ReActAgent(client, tools, 3, "prompt").run("write", session));
            assertEquals(DurableSession.Status.RECOVERY_REQUIRED, blocked.status());
            assertEquals("before", Files.readString(workspace.resolve("answer.txt")));
            assertEquals(1, session.receipts().size());
        }
    }

    @Test
    void internalIllegalArgumentAfterEffectIsNotConfusedWithSchemaRejection(@TempDir Path workspace) throws Exception {
        AtomicInteger models = new AtomicInteger();
        ToolRegistry tools = singleTool(workspace, "effectful_write", (arguments, context) -> {
            Files.writeString(workspace.resolve("effect.txt"), "happened");
            throw new IllegalArgumentException("after effect");
        });
        try (tools; DurableSession session = DurableSession.create(workspace, "write", "prompt", 3, tools.definitions(), Map.of())) {
            LlmClient client = (history, definitions) -> { models.incrementAndGet(); return new LlmResponse("", List.of(new ToolCall("write", "effectful_write", json.createObjectNode())), LlmResponse.FinishReason.TOOL_CALLS); };
            var blocked = assertThrows(RecoveryBlockedException.class, () -> new ReActAgent(client, tools, 3, "prompt").run("write", session));
            assertEquals(DurableSession.Status.OUTCOME_UNKNOWN, blocked.status());
            assertEquals("INVALID_ARGUMENTS", session.receipts().get(0).result().errorCode());
            assertEquals("happened", Files.readString(workspace.resolve("effect.txt")));
            assertEquals(1, models.get());
        }
    }

    @Test
    void pureReadAndSchemaFailuresCanStillAdapt(@TempDir Path workspace) throws Exception {
        for (ToolCall failed : List.of(
                new ToolCall("missing", "read_file", json.createObjectNode().put("path", "absent.txt")),
                new ToolCall("invalid", "execute_command", json.createObjectNode().put("command", "wrong type")))) {
            AtomicInteger models = new AtomicInteger();
            try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
                 DurableSession session = DurableSession.create(workspace, "inspect", "prompt", 3, tools.definitions(), Map.of())) {
                LlmClient client = (history, definitions) -> models.incrementAndGet() == 1
                        ? new LlmResponse("", List.of(failed), LlmResponse.FinishReason.TOOL_CALLS)
                        : new LlmResponse("failure was inspected", List.of(), LlmResponse.FinishReason.STOP);
                AgentResult result = new ReActAgent(client, tools, 3, "prompt").run("inspect", session);
                assertTrue(result.loopCompleted());
                assertEquals(2, models.get());
                assertFalse(session.receipts().get(0).result().success());
            }
        }
    }

    @FunctionalInterface interface Action { ToolExecution execute(com.fasterxml.jackson.databind.JsonNode arguments, ToolContext context) throws Exception; }
    private ToolRegistry singleTool(Path workspace, String name, Action action) {
        ToolRegistry tools = new ToolRegistry(new ToolContext(workspace, Duration.ofSeconds(1)));
        tools.register(new Tool() {
            public String name() { return name; }
            public String description() { return "effect-boundary regression fixture"; }
            public ObjectNode inputSchema() { return json.createObjectNode().put("type", "object"); }
            public ToolExecution execute(com.fasterxml.jackson.databind.JsonNode arguments, ToolContext context) throws Exception { return action.execute(arguments, context); }
        });
        return tools;
    }

    private String sessionId(RecoveryDemoRunner.ProcessResult process) {
        return process.output().lines().filter(line -> line.startsWith("SESSION ")).map(line -> line.substring(8)).findFirst().orElseThrow();
    }
}
