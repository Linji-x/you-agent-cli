package dev.youagent.eval;

import dev.youagent.config.AppConfig;
import dev.youagent.agent.AgentEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.TokenUsage;
import dev.youagent.llm.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class OnlineAgentEvalRunnerTest {
    @Test void interleavedResultsNeedTheMatchingInvocationAndADiagnosisBeforeTheRetry() {
        var runner = new OnlineAgentEvalRunner();
        String command = "{\"command\":[\"java\",\"Broken.java\"]}";
        var diagnosis = new AgentEvent(AgentEvent.Type.TOOL_CALL, 1, "execute_command", command, true, 1, "diagnose", "d");
        var concurrent = new AgentEvent(AgentEvent.Type.TOOL_CALL, 1, "execute_command", command, true, 2, "other", "o");
        var failed = new AgentEvent(AgentEvent.Type.TOOL_RESULT, 1, "execute_command",
                "ERROR[NON_ZERO_EXIT]: MISSING_SYMBOL", false, 3, "diagnose", "d");
        var passed = new AgentEvent(AgentEvent.Type.TOOL_RESULT, 1, "execute_command", "ok", true, 4, "other", "o");
        var retry = new AgentEvent(AgentEvent.Type.TOOL_CALL, 1, "execute_command", command, true, 5, "retry", "r");
        var wrong = new AgentEvent(AgentEvent.Type.TOOL_RESULT, 1, "execute_command", "ok", true, 6, "other", "r");
        var fixed = new AgentEvent(AgentEvent.Type.TOOL_RESULT, 1, "execute_command", "ok", true, 6, "retry", "r");
        assertFalse(runner.procedureVerified("E04", List.of(diagnosis, concurrent, failed, passed)));
        assertFalse(runner.procedureVerified("E04", List.of(diagnosis, failed, retry, wrong)));
        assertTrue(runner.procedureVerified("E04", List.of(diagnosis, concurrent, failed, passed, retry, fixed)));
    }

    @Test
    void injectedClientsExerciseBothArmsWithUsageButNeverWriteOnlineScores(@TempDir Path project) throws Exception {
        Files.createDirectories(project.resolve("eval/online"));
        Files.writeString(project.resolve("eval/online/tasks.json"), "[{\"id\":\"E02\",\"category\":\"file\",\"prompt\":\"Write message.txt with status=ready newline\"}]");
        AppConfig config = config(project, 6);
        ObjectMapper mapper = new ObjectMapper();
        var report = new OnlineAgentEvalRunner().runDeterministic(project, config, 2, (task, strategy, repetition) -> {
            AtomicInteger step = new AtomicInteger();
            return (messages, tools) -> {
                int index = step.getAndIncrement();
                if (strategy.equals("dynamic-dag") && index == 0) {
                    return new LlmResponse("{\"tasks\":[{\"id\":\"write\",\"description\":\"write message.txt\",\"dependsOn\":[]}]}", List.of(), LlmResponse.FinishReason.STOP, new TokenUsage(10L, 2L, 12L));
                }
                if (index == (strategy.equals("dynamic-dag") ? 1 : 0)) {
                    return new LlmResponse("", List.of(new ToolCall("write", "write_file", mapper.createObjectNode().put("path", "message.txt").put("content", "status=ready\n"))), LlmResponse.FinishReason.TOOL_CALLS, new TokenUsage(10L, 2L, 12L));
                }
                return new LlmResponse("done", List.of(), LlmResponse.FinishReason.STOP, new TokenUsage(10L, 2L, 12L));
            };
        });
        assertEquals("deterministic_test", report.evaluationMode()); assertEquals(4, report.total()); assertEquals(4, report.passed());
        assertEquals(2, report.strategySummaries().size()); assertEquals(2, report.pairedResults().size());
        assertTrue(report.pairedResults().stream().allMatch(pair -> pair.outcome().equals("both_pass")));
        assertEquals(64, report.datasetSha256().length()); assertTrue(report.gitDirty());
        assertEquals(List.of("baseline-react", "dynamic-dag", "dynamic-dag", "baseline-react"), report.results().stream().map(OnlineEvaluationReport.CaseResult::strategy).toList());
        for (var row : report.results()) {
            int calls = row.strategy().equals("baseline-react") ? 2 : 3;
            assertEquals(calls, row.usage().calls()); assertEquals(calls * 10L, row.usage().inputTokens());
            assertTrue(row.evidence().passed());
        }
        assertFalse(Files.exists(project.resolve("eval/results/online-latest.json")));
    }

    @Test void modelStopAndContainsTextAreNotAcceptance(@TempDir Path project) throws Exception {
        Files.createDirectories(project.resolve("eval/online"));
        Files.writeString(project.resolve("eval/online/tasks.json"), "[{\"id\":\"E02\",\"category\":\"file\",\"prompt\":\"modify message.txt\"}]");
        var report = new OnlineAgentEvalRunner().runDeterministic(project, config(project, 3), 1,
                (task, strategy, repetition) -> (messages, tools) -> new LlmResponse("Done, all tests passed.", List.of(), LlmResponse.FinishReason.STOP));
        assertEquals(0, report.passed()); assertTrue(report.results().get(0).loopCompleted());
        assertFalse(report.results().get(0).evidence().passed());
        assertNull(report.results().get(0).usage().totalTokens());
    }

    @Test void requestBudgetAppliesToPlannerAndWorkers(@TempDir Path project) throws Exception {
        Files.createDirectories(project.resolve("eval/online"));
        Files.writeString(project.resolve("eval/online/tasks.json"), "[{\"id\":\"E02\",\"category\":\"file\",\"prompt\":\"modify message.txt\"}]");
        var report = new OnlineAgentEvalRunner().runDeterministic(project, config(project, 1), 1,
                (task, strategy, repetition) -> (messages, tools) -> strategy.equals("dynamic-dag")
                        ? new LlmResponse("{\"tasks\":[{\"id\":\"write\",\"description\":\"write message.txt\",\"dependsOn\":[]}]}", List.of(), LlmResponse.FinishReason.STOP)
                        : new LlmResponse("done", List.of(), LlmResponse.FinishReason.STOP));
        assertEquals(1, report.results().get(1).usage().calls()); assertFalse(report.results().get(1).loopCompleted());
        assertThrows(IllegalArgumentException.class, () -> new OnlineAgentEvalRunner().runDeterministic(project, config(project, 1), 11, (task, strategy, repetition) -> null));
    }

    private static AppConfig config(Path project, int rounds) {
        return new AppConfig(URI.create("https://api.example.com/v1"), "", "mock", rounds, Duration.ofSeconds(2), 1_000, 80, 2,
                project.resolve("memory.jsonl"), project.resolve("index.db"));
    }

    @Test void realToolCommandsAndIndependentJavaChecksPassBothArms(@TempDir Path project) throws Exception {
        copyFixtures(project);
        Files.writeString(project.resolve("eval/online/tasks.json"), "[{\"id\":\"E03\",\"category\":\"command\",\"prompt\":\"run Java source\"},{\"id\":\"E04\",\"category\":\"recovery\",\"prompt\":\"observe compiler failure then repair\"}]");
        var report = new OnlineAgentEvalRunner().runDeterministic(project, config(project, 8), 1,
                (task, strategy, repetition) -> scriptedCommandClient(task.id(), strategy, false));
        assertEquals(4, report.passed());
        assertTrue(report.results().stream().allMatch(row -> row.procedureVerified() && row.evidence().passed()));
    }

    @Test void handwrittenCommandMarkerCannotClaimCommandExecution(@TempDir Path project) throws Exception {
        copyFixtures(project);
        Files.writeString(project.resolve("eval/online/tasks.json"), "[{\"id\":\"E03\",\"category\":\"command\",\"prompt\":\"run Java source\"}]");
        var report = new OnlineAgentEvalRunner().runDeterministic(project, config(project, 8), 1,
                (task, strategy, repetition) -> scriptedCommandClient(task.id(), strategy, true));
        assertEquals(0, report.passed());
        assertTrue(report.results().stream().allMatch(row -> row.evidence().passed() && !row.procedureVerified()));
    }

    @Test void repairMayPrecedeDiagnosisInThePlanFileButNotInTheTrace(@TempDir Path project) throws Exception {
        copyFixtures(project);
        Files.writeString(project.resolve("eval/online/tasks.json"),
                "[{\"id\":\"E04\",\"category\":\"repair\",\"prompt\":\"observe compiler failure then repair\"}]");
        var report = new OnlineAgentEvalRunner().runDeterministic(project, config(project, 8), 1,
                (task, strategy, repetition) -> {
                    var script = scriptedCommandClient("E04", "baseline-react", false);
                    if (strategy.equals("baseline-react")) return script;
                    AtomicInteger step = new AtomicInteger();
                    return (messages, tools) -> switch (step.getAndIncrement()) {
                        case 0 -> new LlmResponse("""
                                {"tasks":[{"id":"fix","description":"repair","dependsOn":["diagnose"]},
                                          {"id":"diagnose","description":"run compiler","dependsOn":[]}]}
                                """, List.of(), LlmResponse.FinishReason.STOP);
                        case 2 -> new LlmResponse("compiler failure observed", List.of(), LlmResponse.FinishReason.STOP);
                        default -> script.complete(messages, tools);
                    };
                });
        var dag = report.results().get(1);
        assertTrue(dag.evidence().passed(), dag.error());
        assertTrue(dag.procedureVerified(), dag.error());
    }

    private static dev.youagent.llm.LlmClient scriptedCommandClient(String task, String strategy, boolean fakeMarker) {
        AtomicInteger calls = new AtomicInteger(); ObjectMapper mapper = new ObjectMapper();
        return (messages, tools) -> {
            int index = calls.getAndIncrement();
            if (strategy.equals("dynamic-dag")) {
                if (index == 0) return new LlmResponse("{\"tasks\":[{\"id\":\"work\",\"description\":\"perform assigned objective\",\"dependsOn\":[]}]}", List.of(), LlmResponse.FinishReason.STOP);
                index--;
            }
            String source = task.equals("E03") ? "CommandFixture.java" : "Broken.java";
            if (fakeMarker && index == 0) return toolResponse(mapper, "write_file", mapper.createObjectNode().put("path", "command.ok").put("content", "command verified"));
            if (!fakeMarker && (index == 0 || task.equals("E04") && index == 2)) {
                var args = mapper.createObjectNode(); args.putArray("command").add(Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString()).add(source);
                return toolResponse(mapper, "execute_command", args);
            }
            if (!fakeMarker && task.equals("E04") && index == 1) {
                return toolResponse(mapper, "write_file", mapper.createObjectNode().put("path", "Broken.java").put("content", "public class Broken { public static void main(String[] args) throws Exception { java.nio.file.Files.writeString(java.nio.file.Path.of(\"recovery.ok\"), \"recovered\"); } }"));
            }
            return new LlmResponse("done", List.of(), LlmResponse.FinishReason.STOP);
        };
    }
    private static LlmResponse toolResponse(ObjectMapper mapper, String tool, com.fasterxml.jackson.databind.JsonNode args) {
        return new LlmResponse("", List.of(new ToolCall("call", tool, args)), LlmResponse.FinishReason.TOOL_CALLS);
    }
    private static void copyFixtures(Path project) throws Exception {
        Path source = Path.of("eval/online/fixtures"), target = project.resolve("eval/online/fixtures");
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(destination); else Files.copy(path, destination);
            }
        }
    }
    @Test
    void refusesToCreateResultsWithoutRealProviderConfiguration(@TempDir Path project) {
        AppConfig config = new AppConfig(URI.create("https://api.example.com/v1"), "", "", 3,
                Duration.ofSeconds(1), 1_000, 80, 2,
                project.resolve("memory.jsonl"), project.resolve("index.db"));

        assertThrows(IllegalStateException.class, () -> new OnlineAgentEvalRunner().run(project, config));
        assertFalse(Files.exists(project.resolve("eval/results/online-latest.json")));
    }
}
