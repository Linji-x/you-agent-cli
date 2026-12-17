package dev.youagent.cli;

import dev.youagent.agent.AgentEvent;
import dev.youagent.agent.AgentResult;
import dev.youagent.agent.ReActAgent;
import dev.youagent.benchmark.BenchmarkReport;
import dev.youagent.benchmark.BenchmarkRunner;
import dev.youagent.config.AppConfig;
import dev.youagent.config.EmbeddingConfig;
import dev.youagent.demo.DemoRunner;
import dev.youagent.demo.VerificationDemoRunner;
import dev.youagent.demo.RecoveryDemoRunner;
import dev.youagent.eval.OnlineAgentEvalRunner;
import dev.youagent.eval.OnlineEvaluationReport;
import dev.youagent.eval.RetrievalEvaluationReport;
import dev.youagent.eval.RetrievalEvaluationRunner;
import dev.youagent.llm.OpenAiCompatibleClient;
import dev.youagent.memory.ContextCompactor;
import dev.youagent.memory.LongTermMemory;
import dev.youagent.memory.MemoryFact;
import dev.youagent.mcp.McpManager;
import dev.youagent.mcp.McpConfigLoader;
import dev.youagent.plan.PlanExecuteAgent;
import dev.youagent.plan.PlanRunResult;
import dev.youagent.search.EmbeddingModels;
import dev.youagent.search.SearchHit;
import dev.youagent.search.SqliteCodeIndex;
import dev.youagent.recovery.DurableSession;
import dev.youagent.repair.RepairCampaign;
import dev.youagent.tool.ToolRegistry;
import dev.youagent.verification.FrozenPlanContract;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class YouAgentCli {
    private static final String SYSTEM_PROMPT = """
            You are You Agent CLI, a workspace-scoped coding agent.
            Inspect evidence before editing. Use registered tools for file or command operations.
            Use search_code, find_symbol, and find_relations when indexed code evidence can locate an implementation.
            Never invent tool results. If a tool fails, change the approach instead of repeating it.
            Finish with a concise result and verification evidence.
            """;

    private YouAgentCli() {
    }

    public static void main(String[] args) {
        int exit;
        try {
            exit = run(args, Path.of("."));
        } catch (Exception failure) {
            System.err.println("ERROR: " + safeMessage(failure));
            exit = 1;
        }
        if (exit != 0) {
            System.exit(exit);
        }
    }

    static int run(String[] args, Path workspace) throws Exception {
        if (args.length == 0) {
            return repl(workspace);
        }
        return switch (args[0]) {
            case "--studio" -> {
                if (args.length > 3) throw new IllegalArgumentException("--studio [port] [model.gguf]");
                int port = args.length > 1 ? Integer.parseInt(args[1]) : 8765;
                dev.youagent.server.RepairServer.launch(workspace, port,
                        args.length == 3 ? workspace.resolve(args[2]) : null);
                yield 0;
            }
            case "--repair-eval" -> {
                if (args.length != 3) throw new IllegalArgumentException("--repair-eval <model.gguf> <new-report.json>");
                RepairCampaign.evaluate(workspace, workspace.resolve(args[1]), workspace.resolve(args[2]));
                yield 0;
            }
            case "--repair-replay" -> {
                if (args.length != 2) throw new IllegalArgumentException("--repair-replay <report.json>");
                System.out.println(RepairCampaign.replay(workspace.resolve(args[1])));
                yield 0;
            }
            case "--repair-audit" -> {
                if (args.length != 2) throw new IllegalArgumentException("--repair-audit <report.json>");
                System.out.println(new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter()
                        .writeValueAsString(RepairCampaign.audit(workspace.resolve(args[1]))));
                yield 0;
            }
            case "--help", "-h" -> {
                printHelp();
                yield 0;
            }
            case "--demo" -> {
                System.out.print(new DemoRunner().run());
                yield 0;
            }
            case "--benchmark" -> runBenchmark(workspace);
            case "--verification-demo" -> {
                System.out.print(new VerificationDemoRunner().run());
                yield 0;
            }
            case "--recovery-demo" -> {
                System.out.print(new RecoveryDemoRunner().run());
                yield 0;
            }
            case "--retrieval-eval" -> runRetrievalEvaluation(workspace);
            case "--eval" -> runOnlineEvaluation(workspace, args);
            case "--once" -> runOnce(workspace, joinTail(args));
            case "--plan" -> runPlan(workspace, joinTail(args));
            case "--plan-contract" -> runFrozenPlan(workspace, args);
            case "--session" -> inspectSession(workspace, args);
            case "--resume" -> resumeSession(workspace, args);
            case "--index" -> rebuildIndex(workspace);
            case "--search" -> search(workspace, joinTail(args));
            case "--save" -> saveMemory(workspace, joinTail(args));
            case "--memory" -> listMemory(workspace);
            case "--mcp-status" -> mcpStatus(workspace);
            default -> {
                System.err.println("Unknown option: " + args[0]);
                printHelp();
                yield 2;
            }
        };
    }

    private static int repl(Path workspace) throws Exception {
        AppConfig config = AppConfig.load(workspace);
        System.out.println("You Agent CLI 0.2.0-SNAPSHOT | Java 17 | workspace=" + workspace.toAbsolutePath().normalize());
        System.out.println("Type /help or /exit.");
        System.out.println("Each input starts a separate task; use --resume <id> to continue an interrupted task.");
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        while (true) {
            System.out.print("you> ");
            String line = input.readLine();
            if (line == null || line.strip().equals("/exit")) {
                return 0;
            }
            if (line.isBlank()) {
                continue;
            }
            if (line.strip().equals("/help")) {
                printHelp();
                continue;
            }
            if (line.strip().startsWith("/save ")) {
                saveMemory(workspace, line.strip().substring(6).strip());
                continue;
            }
            if (line.strip().equals("/memory")) {
                listMemory(workspace);
                continue;
            }
            if (line.strip().startsWith("/plan ")) {
                runPlan(workspace, line.strip().substring(6).strip());
                continue;
            }
            if (!config.hasProviderCredentials()) {
                System.out.println("Provider is not configured. Copy .env.example to .env, or run --demo.");
                continue;
            }
            runAgent(config, workspace, line);
        }
    }

    private static int runOnce(Path workspace, String task) throws Exception {
        if (task.isBlank()) {
            System.err.println("--once requires a task");
            return 2;
        }
        AppConfig config = AppConfig.load(workspace);
        if (!config.hasProviderCredentials()) {
            System.err.println("Provider is not configured. Copy .env.example to .env.");
            return 2;
        }
        return runAgent(config, workspace, task);
    }

    private static int runPlan(Path workspace, String task) throws Exception {
        if (task.isBlank()) {
            System.err.println("--plan requires a task");
            return 2;
        }
        AppConfig config = AppConfig.load(workspace);
        if (!config.hasProviderCredentials()) {
            System.err.println("Provider is not configured. Copy .env.example to .env.");
            return 2;
        }
        PlanRunResult result;
        try (ToolRegistry tools = tools(config, workspace);
             McpManager mcp = new McpManager(workspace, tools)) {
            mcp.start();
            result = new PlanExecuteAgent(new OpenAiCompatibleClient(config), tools,
                    config.maxRounds(), config.planMaxParallelism()).run(task);
        }
        printPlan(result);
        System.out.println(result.report().completed()
                ? "PLAN_COMPLETED_UNVERIFIED: no caller-owned acceptance contract"
                : "PLAN_FAILED: execution failed or dependencies were blocked");
        return result.report().completed() ? 0 : 1;
    }

    private static void printPlan(PlanRunResult result) {
        System.out.println("PLAN");
        result.tasks().forEach(planTask -> System.out.println("  " + planTask.id() + " <- "
                + planTask.dependsOn() + " : " + planTask.description()));
        System.out.println("EXECUTION");
        result.tasks().forEach(planTask -> System.out.println("  " + planTask.id() + " -> "
                + result.report().statuses().get(planTask.id()) + " : "
                + oneLine(result.report().outputs().getOrDefault(planTask.id(), "blocked"))));
    }

    private static int runFrozenPlan(Path workspace, String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("--plan-contract requires one JSON contract path");
            return 2;
        }
        // Validate caller-owned input before starting a provider or external MCP servers.
        Path path = workspace.resolve(args[1]).normalize();
        FrozenPlanContract contract = FrozenPlanContract.load(path, workspace);
        AppConfig config = AppConfig.load(workspace);
        if (!config.hasProviderCredentials()) {
            System.err.println("Provider is not configured. Copy .env.example to .env.");
            return 2;
        }
        PlanRunResult result;
        try (ToolRegistry tools = tools(config, workspace);
             McpManager mcp = new McpManager(workspace, tools)) {
            mcp.start();
            result = new PlanExecuteAgent(new OpenAiCompatibleClient(config), tools,
                    config.maxRounds(), config.planMaxParallelism()).runFrozen(contract.objective(), contract);
        }
        printPlan(result);
        boolean accepted = result.report().succeeded();
        System.out.println(accepted ? "ACCEPTED: current workspace satisfies frozen checks"
                : "NOT_ACCEPTED: frozen checks or execution failed");
        return accepted ? 0 : 1;
    }

    private static int runBenchmark(Path workspace) throws Exception {
        BenchmarkReport report = new BenchmarkRunner().run(workspace.toAbsolutePath().normalize());
        System.out.println("Deterministic offline conformance benchmark: "
                + report.passed() + "/" + report.total() + " passed");
        System.out.println("Report: benchmarks/results/latest.md");
        return report.passed() == report.total() ? 0 : 1;
    }

    private static int runRetrievalEvaluation(Path workspace) throws Exception {
        RetrievalEvaluationReport report = new RetrievalEvaluationRunner().run(
                workspace.toAbsolutePath().normalize(), EmbeddingConfig.load(workspace));
        for (var configuration : report.configurations()) {
            System.out.printf("%s Recall@5=%.3f MRR@10=%.3f latency=%.3fms%n", configuration.name(),
                    configuration.recallAt5(), configuration.mrrAt10(), configuration.averageLatencyMs());
        }
        System.out.println("Report: eval/results/retrieval-latest.md");
        return 0;
    }

    private static int runOnlineEvaluation(Path workspace, String[] args) throws Exception {
        int repetitions = 1;
        if (args.length > 2) {
            System.err.println("--eval accepts an optional repetition count (1..10)");
            return 2;
        }
        if (args.length == 2) {
            try {
                repetitions = Integer.parseInt(args[1]);
            } catch (NumberFormatException invalid) {
                System.err.println("--eval repetition count must be an integer (1..10)");
                return 2;
            }
            if (repetitions < 1 || repetitions > 10) {
                System.err.println("--eval repetition count must be 1..10");
                return 2;
            }
        }
        AppConfig config = AppConfig.load(workspace);
        if (!config.hasProviderCredentials()) {
            System.err.println("--eval requires explicit YOU_AGENT_API_KEY, YOU_AGENT_BASE_URL, and YOU_AGENT_MODEL");
            return 2;
        }
        OnlineEvaluationReport report = new OnlineAgentEvalRunner().run(
                workspace.toAbsolutePath().normalize(), config, repetitions);
        System.out.printf("Online evaluation: %d/%d passed (%.1f%%)%n", report.passed(), report.total(),
                report.completionRate() * 100);
        System.out.println("Report: eval/results/online-latest.md");
        return report.passed() == report.total() ? 0 : 1;
    }

    private static int runAgent(AppConfig config, Path workspace, String task) throws Exception {
        OpenAiCompatibleClient client = new OpenAiCompatibleClient(config);
        ContextCompactor compactor = new ContextCompactor(config.contextBudgetTokens(),
                config.compressionTriggerPercent(), 2, 8_000, ContextCompactor::deterministicSummary);
        Map<String, String> boundParameters = runParameters(config, workspace);
        AgentResult result;
        try (ToolRegistry tools = tools(config, workspace);
             McpManager mcp = new McpManager(workspace, tools)) {
            mcp.start();
            if (!boundParameters.equals(runParameters(config, workspace))) {
                throw new IOException("Runtime/MCP configuration changed during initialization");
            }
            String effectivePrompt = SYSTEM_PROMPT + relevantMemory(config, workspace, task);
            ReActAgent agent = new ReActAgent(client, tools, config.maxRounds(),
                    effectivePrompt, () -> false, compactor);
            try (DurableSession session = DurableSession.create(workspace, task,
                    effectivePrompt, config.maxRounds(),
                    tools.definitions(), boundParameters)) {
                System.out.println("SESSION " + session.id());
                result = agent.run(task, session);
            }
        }
        printAgentResult(result);
        return result.loopCompleted() ? 0 : 1;
    }

    private static void printAgentResult(AgentResult result) {
        for (AgentEvent event : result.events()) {
            if (event.type() == AgentEvent.Type.TOOL_CALL || event.type() == AgentEvent.Type.TOOL_RESULT) {
                System.out.printf("[%s] %s %s%n", event.type(), event.name(), oneLine(event.detail()));
            }
        }
        System.out.println(result.answer());
        System.out.println("LOOP " + result.exitReason() + "; task acceptance is UNVERIFIED");
    }

    private static int inspectSession(Path workspace, String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("--session requires one session id");
            return 2;
        }
        try (DurableSession session = DurableSession.open(workspace, args[1])) {
            System.out.println("SESSION " + session.id() + " " + session.status());
        }
        return 0;
    }

    private static int resumeSession(Path workspace, String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("--resume requires one session id");
            return 2;
        }
        try (DurableSession session = DurableSession.open(workspace, args[1])) {
            // Reconcile disk effects before any provider call or MCP initialization.
            session.prepareResume();
            AgentResult recorded = session.terminalResult();
            if (recorded != null) {
                System.out.println("Recorded terminal loop result; no model or tool was re-executed.");
                printAgentResult(recorded);
                return recorded.loopCompleted() ? 0 : 1;
            }
            AppConfig config = AppConfig.load(workspace);
            session.requireRunParameters(runParameters(config, workspace));
            if (!config.hasProviderCredentials()) {
                System.err.println("Provider is not configured. Copy .env.example to .env.");
                return 2;
            }
            try (ToolRegistry tools = tools(config, workspace);
                 McpManager mcp = new McpManager(workspace, tools)) {
                mcp.start();
                session.requireRunParameters(runParameters(config, workspace));
                ContextCompactor compactor = new ContextCompactor(config.contextBudgetTokens(),
                        config.compressionTriggerPercent(), 2, 8_000, ContextCompactor::deterministicSummary);
                AgentResult result = new ReActAgent(new OpenAiCompatibleClient(config), tools,
                        session.maxRounds(), session.systemPrompt(), () -> false, compactor).resume(session);
                printAgentResult(result);
                return result.loopCompleted() ? 0 : 1;
            }
        }
    }

    private static Map<String, String> runParameters(AppConfig config, Path workspace) throws IOException {
        return Map.of("endpointFingerprint", endpointFingerprint(config.baseUri().toString()), "model", config.model(),
                "maxRounds", Integer.toString(config.maxRounds()),
                "commandTimeout", config.commandTimeout().toString(),
                "contextBudgetTokens", Integer.toString(config.contextBudgetTokens()),
                "compressionTriggerPercent", Integer.toString(config.compressionTriggerPercent()),
                "mcpConfigFingerprint", new McpConfigLoader().fingerprint(workspace.resolve(".you-agent/mcp.json")),
                "compaction", "deterministic-v1");
    }

    private static String endpointFingerprint(String endpoint) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(endpoint.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static int mcpStatus(Path workspace) throws Exception {
        AppConfig config = AppConfig.load(workspace);
        try (ToolRegistry tools = tools(config, workspace);
             McpManager manager = new McpManager(workspace, tools)) {
            manager.start();
            if (manager.statuses().isEmpty()) {
                System.out.println("No MCP servers configured at " + manager.configFile());
            } else {
                manager.statuses().forEach(status -> System.out.printf("%s %s tools=%d %s%n",
                        status.name(), status.lifecycle(), status.toolCount(), status.detail()));
            }
        }
        return 0;
    }

    private static int saveMemory(Path workspace, String fact) throws Exception {
        if (fact.isBlank()) {
            System.err.println("--save requires a stable fact");
            return 2;
        }
        AppConfig config = AppConfig.load(workspace);
        MemoryFact saved = new LongTermMemory(config.memoryFile()).save(projectScope(workspace), fact);
        System.out.println("Saved memory " + saved.id());
        return 0;
    }

    private static int listMemory(Path workspace) throws Exception {
        AppConfig config = AppConfig.load(workspace);
        List<MemoryFact> facts = new LongTermMemory(config.memoryFile()).listVisible(projectScope(workspace));
        if (facts.isEmpty()) {
            System.out.println("No visible memories.");
        } else {
            facts.forEach(fact -> System.out.println(fact.id() + " [" + fact.scope() + "] " + fact.content()));
        }
        return 0;
    }

    private static String relevantMemory(AppConfig config, Path workspace, String task) {
        try {
            List<MemoryFact> facts = new LongTermMemory(config.memoryFile()).search(projectScope(workspace), task, 5);
            if (facts.isEmpty()) {
                return "";
            }
            StringBuilder context = new StringBuilder("\nRelevant explicit long-term memory:\n");
            facts.forEach(fact -> context.append("- ").append(fact.content()).append('\n'));
            return context.toString();
        } catch (IOException failure) {
            return "";
        }
    }

    private static String projectScope(Path workspace) {
        return "project:" + workspace.toAbsolutePath().normalize().toString().toLowerCase();
    }

    private static int rebuildIndex(Path workspace) throws Exception {
        AppConfig config = AppConfig.load(workspace);
        try (SqliteCodeIndex index = new SqliteCodeIndex(workspace, config.indexFile(),
                EmbeddingModels.from(EmbeddingConfig.load(workspace)))) {
            int chunks = index.rebuild();
            System.out.println("Indexed " + chunks + " Java chunks into " + config.indexFile());
        }
        return 0;
    }

    private static int search(Path workspace, String query) throws Exception {
        if (query.isBlank()) {
            System.err.println("--search requires a query");
            return 2;
        }
        AppConfig config = AppConfig.load(workspace);
        try (SqliteCodeIndex index = new SqliteCodeIndex(workspace, config.indexFile(),
                EmbeddingModels.from(EmbeddingConfig.load(workspace)))) {
            for (SearchHit hit : index.search(query, 10)) {
                System.out.printf("%.3f %s:%d %s [%s]%n", hit.score(), hit.chunk().path(),
                        hit.chunk().startLine(), hit.chunk().symbol(), hit.chunk().type());
            }
        }
        return 0;
    }

    private static String joinTail(String[] args) {
        return String.join(" ", Arrays.copyOfRange(args, 1, args.length)).strip();
    }

    private static ToolRegistry tools(AppConfig config, Path workspace) throws IOException {
        return ToolRegistry.standard(workspace, config.commandTimeout(), config.indexFile(),
                EmbeddingModels.from(EmbeddingConfig.load(workspace)));
    }

    private static String oneLine(String value) {
        String normalized = value.replaceAll("\\s+", " ").strip();
        return normalized.length() <= 160 ? normalized : normalized.substring(0, 160) + "…";
    }

    private static String safeMessage(Exception failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static void printHelp() {
        System.out.println("""
                You Agent CLI

                One-command start:
                  Windows: .\\run.ps1
                  macOS/Linux: ./run.sh

                Commands:
                  --demo                 offline input -> plan -> tools -> result demo
                  --benchmark            run the 25-task deterministic offline conformance benchmark
                  --verification-demo    reject a false claim and accept independently checked output (offline)
                  --recovery-demo        replay real process crashes and bounded recovery (offline)
                  --repair-eval <gguf> <json>   run paired Java guard repairs with a local model
                  --repair-replay <json>        recompile published candidates offline
                  --repair-audit <json>         audit guard-v1 passes against independent boundary grids
                  --studio [port] [gguf]        local repair console at http://127.0.0.1:8765
                  --retrieval-eval       run the labeled code-retrieval evaluation
                  --eval [1..10]         compare ReAct/DAG on the same tasks (credentials required)
                  --once <task>          run and journal one ReAct task; prints resumable session id
                  --session <id>         inspect durable task status without a model call
                  --resume <id>          resume a bounded local task after disk preflight
                  --plan <task>          execute a model-generated DAG; completion remains unverified
                  --plan-contract <json> execute a caller-frozen DAG with independent artifact checks
                  --index                rebuild the local Java AST/SQLite index
                  --search <query>       query the hybrid code index
                  --save <fact>          explicitly persist a project-scoped fact
                  --memory               list project-visible long-term memory
                  --mcp-status           initialize configured MCP servers and show status
                  --help                 show this help
                """);
    }
}
