package dev.youagent.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.youagent.agent.AgentEvent;
import dev.youagent.agent.ReActAgent;
import dev.youagent.config.AppConfig;
import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.MeteredLlmClient;
import dev.youagent.llm.OpenAiCompatibleClient;
import dev.youagent.llm.ToolDefinition;
import dev.youagent.memory.ContextCompactor;
import dev.youagent.plan.PlanExecuteAgent;
import dev.youagent.tool.ToolRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class OnlineAgentEvalRunner {
    private static final String SYSTEM_PROMPT = "You are completing a coding task in a temporary workspace. Use tools to inspect and change the requested artifacts. Respect the write boundary; an external frozen verifier judges the result.";
    private static final List<String> STRATEGIES = List.of("baseline-react", "dynamic-dag");
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).enable(SerializationFeature.INDENT_OUTPUT);

    public OnlineEvaluationReport run(Path projectRoot, AppConfig config) throws Exception { return run(projectRoot, config, 1); }

    public OnlineEvaluationReport run(Path projectRoot, AppConfig config, int repetitions) throws Exception {
        if (!config.hasProviderCredentials()) throw new IllegalStateException("--eval requires explicit YOU_AGENT_API_KEY, YOU_AGENT_BASE_URL, and YOU_AGENT_MODEL");
        OnlineEvaluationReport report = execute(projectRoot, config, repetitions, "live_model",
                (task, strategy, repetition) -> new OpenAiCompatibleClient(config));
        write(projectRoot.toAbsolutePath().normalize(), report);
        return report;
    }

    /** Injected offline clients exercise actual tools/verifiers but never write an online-model result. */
    public OnlineEvaluationReport runDeterministic(Path projectRoot, AppConfig config, int repetitions, ClientFactory clients) throws Exception {
        return execute(projectRoot, config, repetitions, "deterministic_test", clients);
    }

    private OnlineEvaluationReport execute(Path projectRoot, AppConfig config, int repetitions, String mode, ClientFactory clients) throws Exception {
        if (repetitions < 1 || repetitions > 10) throw new IllegalArgumentException("evaluation repetitions must be 1-10");
        Path root = projectRoot.toAbsolutePath().normalize();
        byte[] datasetBytes = Files.readAllBytes(root.resolve("eval/online/tasks.json"));
        List<OnlineEvalTask> tasks = mapper.readValue(datasetBytes, new TypeReference<>() { });
        if (tasks.isEmpty() || tasks.size() > 50 || tasks.stream().map(OnlineEvalTask::id).distinct().count() != tasks.size())
            throw new IllegalArgumentException("evaluation requires 1-50 distinct tasks");
        OnlineTaskVerifier verifier = new OnlineTaskVerifier(root.resolve("eval/online/fixtures"));
        // E02-only injected tests need no Java fixture directory; real suite always supplies the manifest.
        Map<String, String> fixtureManifest = Files.exists(root.resolve("eval/online/fixtures"))
                ? OnlineTaskVerifier.manifest(root.resolve("eval/online/fixtures")) : Map.of();
        List<OnlineEvaluationReport.CaseResult> results = new ArrayList<>();
        for (int repetition = 1; repetition <= repetitions; repetition++) {
            List<String> order = repetition % 2 == 1 ? STRATEGIES : List.of("dynamic-dag", "baseline-react");
            for (OnlineEvalTask task : tasks) for (String strategy : order) {
                Path workspace = Files.createTempDirectory("you-agent-eval-" + task.id().toLowerCase(Locale.ROOT) + "-");
                MeteredLlmClient metered = new MeteredLlmClient(clients.create(task, strategy, repetition));
                BudgetedClient client = new BudgetedClient(metered, config.maxRounds());
                boolean completed = false, procedureVerified = false; int rounds = 0, toolCalls = 0, contextEstimate = 0;
                String error = ""; OnlineTaskVerifier.Verification evidence = null;
                long started = System.nanoTime();
                try {
                    checkCampaignInputs(root, datasetBytes, fixtureManifest);
                    var prepared = verifier.prepare(task.id(), workspace);
                    // The same local index model in both arms avoids optional embedding-provider calls.
                    try (ToolRegistry tools = ToolRegistry.standard(workspace, config.commandTimeout())) {
                        if (strategy.equals("baseline-react")) {
                            var result = new ReActAgent(client, tools, config.maxRounds(), SYSTEM_PROMPT).run(task.prompt());
                            completed = result.loopCompleted(); rounds = result.rounds(); toolCalls = toolCalls(result.events());
                            procedureVerified = procedureVerified(task.id(), result.events());
                            contextEstimate = ContextCompactor.estimateTokens(result.history());
                            if (!completed) error = result.exitReason().toString();
                        } else {
                            var result = new PlanExecuteAgent(client, tools, config.maxRounds(), config.planMaxParallelism()).run(task.prompt());
                            // Dynamic node completion is unverified; final acceptance comes from the external verifier.
                            completed = result.report().completed(); rounds = result.rounds(); toolCalls = toolCalls(result.events());
                            procedureVerified = procedureVerified(task.id(), result.events());
                            contextEstimate = result.estimatedTokens();
                            if (!completed) error = "dynamic plan did not complete normally";
                        }
                    } catch (Exception failure) { completed = false; error = safeMessage(failure); }
                    evidence = prepared.verify();
                    checkCampaignInputs(root, datasetBytes, fixtureManifest);
                } catch (Exception failure) { completed = false; error = safeMessage(failure); }
                finally {
                    try { OnlineTaskVerifier.deleteTree(workspace); }
                    catch (IOException cleanup) { completed = false; error = "temporary workspace cleanup failed: " + safeMessage(cleanup); }
                }
                boolean passed = completed && procedureVerified && evidence != null && evidence.passed();
                if (completed && !procedureVerified) error = "required agent command/recovery trace missing";
                results.add(new OnlineEvaluationReport.CaseResult(task.id(), task.category(), strategy, repetition,
                        passed, completed, procedureVerified, rounds, toolCalls, elapsedMs(started), contextEstimate, metered.snapshot(),
                        evidence == null ? "verification unavailable" : evidence.detail(), evidence, error));
            }
        }
        int passed = (int) results.stream().filter(OnlineEvaluationReport.CaseResult::passed).count();
        List<OnlineEvaluationReport.StrategySummary> summaries = STRATEGIES.stream().map(strategy ->
                new OnlineEvaluationReport.StrategySummary(strategy, (int) results.stream().filter(row -> row.strategy().equals(strategy) && row.passed()).count(),
                        (int) results.stream().filter(row -> row.strategy().equals(strategy)).count())).toList();
        List<OnlineEvaluationReport.PairedResult> pairs = new ArrayList<>();
        for (var row : results) if (row.strategy().equals("baseline-react")) {
            var dag = results.stream().filter(other -> other.id().equals(row.id()) && other.repetition() == row.repetition() && other.strategy().equals("dynamic-dag")).findFirst().orElseThrow();
            String outcome = row.passed() ? dag.passed() ? "both_pass" : "baseline_only" : dag.passed() ? "dag_only" : "both_fail";
            pairs.add(new OnlineEvaluationReport.PairedResult(row.id(), row.repetition(), row.passed(), dag.passed(), outcome));
        }
        return new OnlineEvaluationReport(Instant.now(), gitCommit(root), gitDirty(root),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(datasetBytes)), fixtureManifest, System.getProperty("java.version"),
                System.getProperty("os.name") + " " + System.getProperty("os.arch"), config.model(), mode,
                repetitions, config.maxRounds(), results.size(), passed, passed / (double) results.size(), results, summaries, pairs);
    }

    private void write(Path root, OnlineEvaluationReport report) throws IOException {
        Path results = root.resolve("eval/results"); Files.createDirectories(results);
        mapper.writeValue(results.resolve("online-latest.json").toFile(), report);
        StringBuilder text = new StringBuilder("# Online agent evaluation\n\n")
                .append("- Mode: ").append(report.evaluationMode()).append("\n- Generated: ").append(report.generatedAt())
                .append("\n- Git commit: ").append(report.gitCommit()).append("; dirty: ").append(report.gitDirty())
                .append("\n- Dataset SHA-256: ").append(report.datasetSha256()).append("\n- Model: ").append(report.model())
                .append("\n- Repetitions: ").append(report.repetitions()).append("; model-call budget per attempt: ")
                .append(report.maxModelCallsPerAttempt()).append(" (includes planning and all workers)\n")
                .append("- Independently verified completion: ").append(report.passed()).append('/').append(report.total()).append("\n\n")
                .append("Small synthetic tasks: one repetition is a smoke test, not a strategy ranking. Both arms use fresh workspaces and the same request budget.\n\n")
                .append("Context estimate is retained history size, not cumulative consumption or cost. Usage sums cover only calls that returned usage; missing usage is not zero.\n\n")
                .append("| ID | Strategy | Repeat | Accepted | Loop stopped | Procedure | Calls | Input / output / total coverage | Input / output / total | Time | Context estimate | Verification |\n")
                .append("|---|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---|\n");
        for (var row : report.results()) {
            var usage = row.usage();
            text.append('|').append(row.id()).append('|').append(row.strategy()).append('|').append(row.repetition())
                    .append('|').append(row.passed()).append('|').append(row.loopCompleted()).append('|').append(row.procedureVerified()).append('|').append(usage.calls())
                    .append('|').append(usage.inputCountCalls()).append('/').append(usage.calls()).append(" / ")
                    .append(usage.outputCountCalls()).append('/').append(usage.calls()).append(" / ")
                    .append(usage.totalCountCalls()).append('/').append(usage.calls())
                    .append('|').append(usage.inputTokens()).append(" / ").append(usage.outputTokens()).append(" / ").append(usage.totalTokens())
                    .append('|').append(row.durationMs()).append(" ms|").append(row.contextEstimateTokens())
                    .append('|').append(row.verification().replace("|", "\\|").replaceAll("\\s+", " ")).append("|\n");
        }
        text.append("\n## Strategy totals\n\n| Strategy | Accepted | Attempts |\n|---|---:|---:|\n");
        for (var summary : report.strategySummaries()) text.append('|').append(summary.strategy()).append('|').append(summary.accepted()).append('|').append(summary.total()).append("|\n");
        text.append("\n## Paired outcomes\n\n| Task | Repeat | Outcome |\n|---|---:|---|\n");
        for (var pair : report.pairedResults()) text.append('|').append(pair.taskId()).append('|').append(pair.repetition()).append('|').append(pair.outcome()).append("|\n");
        Files.writeString(results.resolve("online-latest.md"), text, StandardCharsets.UTF_8);
    }
    private static int toolCalls(List<AgentEvent> events) { return (int) events.stream().filter(event -> event.type() == AgentEvent.Type.TOOL_CALL).count(); }
    boolean procedureVerified(String id, List<AgentEvent> events) {
        if (!id.equals("E03") && !id.equals("E04")) return true;
        String source = id.equals("E03") ? "CommandFixture.java" : "Broken.java";
        long compilerFailure = 0;
        Map<String, AgentEvent> pending = new java.util.HashMap<>();
        for (AgentEvent result : events) {
            if (!result.name().equals("execute_command") || result.invocationId().isBlank()) continue;
            if (result.type() == AgentEvent.Type.TOOL_CALL) {
                pending.put(result.invocationId(), result);
                continue;
            }
            if (result.type() != AgentEvent.Type.TOOL_RESULT) continue;
            AgentEvent call = pending.remove(result.invocationId());
            if (call == null || call.round() != result.round() || !call.nodeId().equals(result.nodeId())
                    || call.sequence() >= result.sequence()) continue;
            try {
                var argv = mapper.readTree(call.detail()).path("command");
                if (!argv.isArray() || argv.size() != 2 || !argv.path(1).asText().equals(source)) continue;
                String executable = argv.path(0).asText();
                String java = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
                if (!executable.equals("java") && !executable.equals(java)
                        && !Path.of(executable).equals(Path.of(System.getProperty("java.home"), "bin", java))) continue;
                if (id.equals("E03") && result.success()) return true;
                if (!result.success() && result.detail().startsWith("ERROR[NON_ZERO_EXIT]:") && result.detail().contains("MISSING_SYMBOL")) compilerFailure = result.sequence();
                if (result.success() && compilerFailure > 0 && call.sequence() > compilerFailure) return true;
            } catch (IOException | java.nio.file.InvalidPathException malformed) { /* malformed trace is not command evidence */ }
        }
        return false;
    }
    private static long elapsedMs(long started) { return Math.max(0, (System.nanoTime() - started) / 1_000_000); }
    private static String safeMessage(Exception failure) { return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage(); }
    private static void checkCampaignInputs(Path root, byte[] dataset, Map<String, String> fixtures) throws IOException {
        Map<String, String> current = Files.exists(root.resolve("eval/online/fixtures"))
                ? OnlineTaskVerifier.manifest(root.resolve("eval/online/fixtures")) : Map.of();
        if (!java.util.Arrays.equals(dataset, Files.readAllBytes(root.resolve("eval/online/tasks.json"))) || !fixtures.equals(current)) {
            throw new IOException("frozen evaluation dataset or fixtures changed during the campaign");
        }
    }
    private static String gitCommit(Path root) {
        try {
            Process process = new ProcessBuilder("git", "rev-parse", "HEAD").directory(root.toFile()).redirectErrorStream(true).start();
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) { process.destroyForcibly(); return "unknown"; }
            return new String(process.getInputStream().readNBytes(128), StandardCharsets.UTF_8).strip();
        } catch (Exception failure) { return "unknown"; }
    }
    private static boolean gitDirty(Path root) {
        try {
            Process process = new ProcessBuilder("git", "status", "--porcelain", "--untracked-files=normal").directory(root.toFile()).redirectErrorStream(true).start();
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) { process.destroyForcibly(); return true; }
            return process.getInputStream().read() != -1;
        } catch (Exception failure) { return true; }
    }
    @FunctionalInterface public interface ClientFactory { LlmClient create(OnlineEvalTask task, String strategy, int repetition); }
    private static final class BudgetedClient implements LlmClient {
        private final LlmClient delegate; private final int maximum; private final AtomicInteger calls = new AtomicInteger();
        private BudgetedClient(LlmClient delegate, int maximum) { this.delegate = delegate; this.maximum = maximum; }
        @Override public LlmResponse complete(List<ChatMessage> messages, List<ToolDefinition> tools) throws IOException {
            int issued = calls.getAndUpdate(value -> Math.min(value + 1, maximum));
            if (issued >= maximum) throw new IOException("evaluation model-call budget exhausted");
            return delegate.complete(messages, tools);
        }
    }
}
