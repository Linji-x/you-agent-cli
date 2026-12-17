package dev.youagent.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.youagent.agent.AgentResult;
import dev.youagent.agent.ReActAgent;
import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolCall;
import dev.youagent.llm.ToolDefinition;
import dev.youagent.recovery.DurableSession;
import dev.youagent.recovery.RecoveryBlockedException;
import dev.youagent.tool.Tool;
import dev.youagent.tool.ToolContext;
import dev.youagent.tool.ToolExecution;
import dev.youagent.tool.ToolRegistry;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Offline, real JVM restarts through the same ReAct/session code as --resume. */
public final class RecoveryDemoRunner {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String TASK = "TASK-RECOVERY-001: replace Greeting.greet with recovered and save the task marker";
    public static final String PROMPT = "Use the local tools and preserve the original task across restart.";
    public static final Map<String, String> PARAMETERS = Map.of("clientMode", "offline-script-v1");
    private static final String BEFORE = "public final class Greeting { public static String greet() { return \"before\"; } }\n";
    private static final String AFTER = "public final class Greeting { public static String greet() { return \"recovered\"; } }\n";
    public record ProcessResult(int exitCode, String output) { }
    public record CaseResult(String sessionId, int crashExitCode, int resumeExitCode,
                             String resumeOutput, DurableSession.SessionInfo session,
                             int receiptCount, int reconstructedReceipts, int modelRequests) { }

    public String run() throws Exception {
        Path temporary = Files.createTempDirectory("you-agent-recovery-demo-");
        try {
            StringBuilder report = new StringBuilder("Deterministic recovery replay: real JVM crash/restart, no provider calls.\n");
            for (DurableSession.FaultPoint point : DurableSession.FaultPoint.values()) {
                Path workspace = temporary.resolve("write-" + point);
                CaseResult result = runCase(workspace, "write", point, 3);
                if (result.crashExitCode() != 86 || result.resumeExitCode() != 0 || result.session().roundsUsed() != 2
                        || result.receiptCount() != 2 || result.modelRequests() != 2) throw new IOException("Write restart did not preserve task/batch/budget");
                verifyWorkspace(workspace);
                report.append("write_").append(point).append(": crash=86 resume=0 rounds=2/3 frozen Java checks=PASS\n");
            }
            for (String kind : List.of("command", "mcp")) {
                Path workspace = temporary.resolve(kind);
                CaseResult result = runCase(workspace, kind, DurableSession.FaultPoint.AFTER_EFFECT, 3);
                if (result.crashExitCode() != 86 || result.resumeExitCode() != 3
                        || result.session().status() != DurableSession.Status.OUTCOME_UNKNOWN
                        || result.modelRequests() != 1 || effectCount(workspace) != 1) throw new IOException("Unknown side effect was not stopped");
                report.append(kind).append("_AFTER_EFFECT: OUTCOME_UNKNOWN; effect count=1, no model/tool replay\n");
            }
            report.append("The MCP case uses a local effectful tool fixture, not a live MCP service.\n");
            report.append("Scope: one ReAct task; source-hash proof for local replacement writes; no DAG, remote, exactly-once, or hostile-code sandbox guarantee.\n");
            return report.toString();
        } finally { deleteTree(temporary); }
    }

    public CaseResult runCase(Path workspace, String kind, DurableSession.FaultPoint point, int budget) throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("Greeting.java"), BEFORE, StandardCharsets.UTF_8);
        ProcessResult first = worker(workspace, "start", kind, point.name(), Integer.toString(budget));
        String id = first.output().lines().filter(line -> line.startsWith("SESSION "))
                .map(line -> line.substring(8)).findFirst().orElseThrow(() -> new IOException("Worker did not emit a session id: " + first.output()));
        return resumeCase(workspace, kind, id, first.exitCode());
    }

    public CaseResult resumeCase(Path workspace, String kind, String id, int crashCode) throws Exception {
        ProcessResult second = worker(workspace, "resume", kind, id);
        try (DurableSession session = DurableSession.open(workspace, id)) {
            int reconstructed = (int) session.receipts().stream().filter(DurableSession.Receipt::reconstructed).count();
            Path count = workspace.resolve(".you-agent/demo-model-requests.txt");
            int requests = Files.exists(count) ? Integer.parseInt(Files.readString(count)) : 0;
            return new CaseResult(id, crashCode, second.exitCode(), second.output(), session.status(),
                    session.receipts().size(), reconstructed, requests);
        }
    }

    public ProcessResult startWorker(Path workspace, String kind, DurableSession.FaultPoint point, int budget) throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("Greeting.java"), BEFORE, StandardCharsets.UTF_8);
        return worker(workspace, "start", kind, point.name(), Integer.toString(budget));
    }

    /** Compile/run tests authored outside the resumed candidate's write scope. */
    public void verifyWorkspace(Path workspace) throws Exception {
        if (!Files.readString(workspace.resolve("task-marker.txt")).equals(TASK)) throw new IOException("Remaining saved batch did not run");
        Path build = Files.createTempDirectory("you-agent-recovery-acceptance-");
        try {
            Path tests = build.resolve("RecoveryAcceptance.java");
            Files.writeString(tests, """
                    public final class RecoveryAcceptance {
                        public static void main(String[] args) {
                            if (!"recovered".equals(Greeting.greet())) throw new AssertionError("Greeting.greet mismatch");
                            System.out.println("RECOVERY_ACCEPTANCE_PASS");
                        }
                    }
                    """, StandardCharsets.UTF_8);
            ProcessResult compile = process(build, List.of(binary("javac"), "--release", "17", "-encoding", "UTF-8", "-d", build.toString(),
                    workspace.resolve("Greeting.java").toAbsolutePath().toString(), tests.toString()));
            if (compile.exitCode() != 0) throw new IOException("Frozen recovery compile failed: " + compile.output());
            ProcessResult execute = process(build, List.of(binary("java"), "-cp", build.toString(), "RecoveryAcceptance"));
            if (execute.exitCode() != 0 || !execute.output().strip().equals("RECOVERY_ACCEPTANCE_PASS")) throw new IOException("Frozen recovery assertion failed: " + execute.output());
        } finally { deleteTree(build); }
    }

    public static int effectCount(Path workspace) throws IOException {
        Path effect = workspace.resolve("effect-count.txt");
        return Files.exists(effect) ? Files.readAllLines(effect).size() : 0;
    }

    private ProcessResult worker(Path workspace, String... arguments) throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator)))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString()).reduce((a, b) -> a + File.pathSeparator + b).orElseThrow();
        java.util.ArrayList<String> command = new java.util.ArrayList<>(List.of(binary("java"), "-cp", classpath,
                RecoveryDemoRunner.class.getName(), "worker", workspace.toAbsolutePath().toString()));
        command.addAll(List.of(arguments));
        return process(workspace, command);
    }

    private static String binary(String name) throws IOException {
        Path executable = Path.of(System.getProperty("java.home"), "bin", name + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : ""));
        if (!Files.isRegularFile(executable)) throw new IOException("Recovery replay requires a JDK with " + name);
        return executable.toString();
    }

    private static ProcessResult process(Path directory, List<String> command) throws Exception {
        Path log = Files.createTempFile("you-agent-recovery-process-", ".log");
        try {
            Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(3, TimeUnit.SECONDS);
                throw new IOException("Recovery replay subprocess timed out");
            }
            return new ProcessResult(process.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
        } finally { Files.deleteIfExists(log); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && args[0].startsWith("effect")) {
            Files.writeString(Path.of(args[1], "effect-count.txt"), "effect\n", StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            if (args[0].equals("effect-fail")) System.exit(7);
            if (args[0].equals("effect-hang")) Thread.sleep(30_000);
            return;
        }
        if (args.length < 5 || !args[0].equals("worker")) throw new IllegalArgumentException("Internal offline recovery worker arguments required");
        Path workspace = Path.of(args[1]);
        String mode = args[2], kind = args[3];
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(kind.equals("timeout_command") ? 2 : 5))) {
            if (kind.equals("mcp")) tools.register(localMcpFixture());
            if (mode.equals("start")) {
                DurableSession.FaultPoint point = DurableSession.FaultPoint.valueOf(args[4]);
                int budget = Integer.parseInt(args[5]);
                try (DurableSession session = DurableSession.create(workspace, TASK, PROMPT, budget, tools.definitions(), PARAMETERS)) {
                    System.out.println("SESSION " + session.id());
                    System.out.flush();
                    session.faultInjector((at, call) -> { if (at == point) Runtime.getRuntime().halt(86); });
                    new ReActAgent(script(workspace, kind), tools, budget, PROMPT).run(TASK, session);
                    throw new IllegalStateException("Expected a controlled process crash");
                }
            } else if (mode.equals("resume")) {
                try (DurableSession session = DurableSession.open(workspace, args[4])) {
                    session.requireRunParameters(PARAMETERS);
                    AgentResult result = new ReActAgent(script(workspace, kind), tools, session.maxRounds(), PROMPT).resume(session);
                    System.out.println("RESULT " + result.exitReason() + " rounds=" + result.rounds());
                    if (!result.loopCompleted()) System.exit(1);
                } catch (RecoveryBlockedException blocked) {
                    System.out.println(blocked.getMessage());
                    System.exit(3);
                }
            } else throw new IllegalArgumentException("Unknown recovery worker mode");
        }
    }

    private static LlmClient script(Path workspace, String kind) {
        return (history, definitions) -> {
            if (history.stream().noneMatch(message -> message.role().equals("user") && TASK.equals(message.content()))) throw new IOException("Original task lost on restart");
            Path count = workspace.resolve(".you-agent/demo-model-requests.txt");
            Files.createDirectories(count.getParent());
            int requests = Files.exists(count) ? Integer.parseInt(Files.readString(count)) : 0;
            Files.writeString(count, Integer.toString(requests + 1));
            boolean priorResponse = history.stream().anyMatch(message -> message.role().equals("assistant"));
            if (kind.equals("unknown_tool")) {
                return new LlmResponse("", List.of(new ToolCall("missing", "missing_tool", JSON.createObjectNode())), LlmResponse.FinishReason.TOOL_CALLS);
            }
            if (kind.equals("unknown_batch")) {
                return new LlmResponse("", java.util.stream.IntStream.range(0, 4)
                        .mapToObj(index -> new ToolCall("missing-" + index, "missing_tool", JSON.createObjectNode())).toList(),
                        LlmResponse.FinishReason.TOOL_CALLS);
            }
            if (priorResponse) return new LlmResponse("The saved task has finished; inspect external checks.", List.of(), LlmResponse.FinishReason.STOP);
            if (kind.equals("write") || kind.equals("write_length")) {
                return new LlmResponse("", List.of(
                        new ToolCall("replace", "write_file", JSON.createObjectNode().put("path", "Greeting.java").put("content", AFTER)),
                        new ToolCall("marker", "write_file", JSON.createObjectNode().put("path", "task-marker.txt").put("content", TASK))),
                        kind.equals("write_length") ? LlmResponse.FinishReason.LENGTH : LlmResponse.FinishReason.TOOL_CALLS);
            }
            if (kind.equals("mcp")) return new LlmResponse("", List.of(new ToolCall("remote", "mcp__demo__write", JSON.createObjectNode())), LlmResponse.FinishReason.TOOL_CALLS);
            ObjectNode arguments = JSON.createObjectNode();
            arguments.putArray("command").add(binary("java")).add("-cp").add(System.getProperty("java.class.path"))
                    .add(RecoveryDemoRunner.class.getName())
                    .add(kind.equals("failed_command") ? "effect-fail" : kind.equals("timeout_command") ? "effect-hang" : "effect")
                    .add(workspace.toString());
            return new LlmResponse("", List.of(new ToolCall("command", "execute_command", arguments)), LlmResponse.FinishReason.TOOL_CALLS);
        };
    }

    private static Tool localMcpFixture() {
        return new Tool() {
            public String name() { return "mcp__demo__write"; }
            public String description() { return "Local effectful MCP-name fixture; no remote service"; }
            public ObjectNode inputSchema() { return JSON.createObjectNode().put("type", "object"); }
            public ToolExecution execute(JsonNode arguments, ToolContext context) throws Exception {
                Files.writeString(context.workspace().resolve("effect-count.txt"), "effect\n", StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                return ToolExecution.success("local remote-effect fixture wrote once");
            }
        };
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var files = Files.walk(root)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
