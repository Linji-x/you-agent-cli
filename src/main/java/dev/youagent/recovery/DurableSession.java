package dev.youagent.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.youagent.agent.AgentEvent;
import dev.youagent.agent.AgentResult;
import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolCall;
import dev.youagent.llm.ToolDefinition;
import dev.youagent.tool.ToolExecution;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Single-process/single-ReAct session checkpoints. Only local deterministic
 * replacement writes can be reconciled automatically. Runtime files are
 * private workspace state and must not be committed. Atomic snapshots cover
 * process-restart windows; this is not an exactly-once or power-loss guarantee.
 */
public final class DurableSession implements AutoCloseable {
    public enum Status { ACTIVE, LOOP_ENDED, FAILED, OUTCOME_UNKNOWN, RECOVERY_REQUIRED }
    public enum FaultPoint { AFTER_INTENT, AFTER_EFFECT, AFTER_RECEIPT }
    @FunctionalInterface public interface FaultInjector { void at(FaultPoint point, ToolCall call); }
    public record SessionInfo(String id, Status status, String task, int roundsUsed, int maxRounds,
                              int pendingIndex, int pendingCount, String detail, String exitReason) { }
    public record Intent(int round, int index, ToolCall call,
                         Map<String, WorkspaceManifest.Entry> before,
                         Map<String, WorkspaceManifest.Entry> after, ToolExecution preDispatchFailure) { }
    public record Receipt(int round, int index, ToolCall call, ToolExecution result,
                          boolean reconstructed, Map<String, WorkspaceManifest.Entry> after) { }

    // Public bean fields permit Jackson round-tripping without bespoke serializers.
    public static final class Data {
        public int schemaVersion = 1;
        public String id;
        public String workspace;
        public String task;
        public String systemPrompt;
        public int maxRounds;
        public List<ToolDefinition> tools = new ArrayList<>();
        public Map<String, String> runParameters = new TreeMap<>();
        public Map<String, WorkspaceManifest.Entry> manifest = new TreeMap<>();
        public List<ChatMessage> history = new ArrayList<>();
        public List<ChatMessage> auditHistory = new ArrayList<>();
        public List<AgentEvent> events = new ArrayList<>();
        public List<Receipt> receipts = new ArrayList<>();
        public int roundsUsed;
        public String phase = "READY";
        public LlmResponse response;
        public List<ToolCall> pending = new ArrayList<>();
        public List<ToolCall> skipped = new ArrayList<>();
        public int pendingIndex;
        public Intent intent;
        public String failureFingerprint;
        public int identicalFailures;
        public Status status = Status.ACTIVE;
        public String detail = "";
        public String exitReason = "";
        public String answer = "";
        public long revision;
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path workspace;
    private final Path file;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final Data data;
    private FaultInjector faults = (point, call) -> { };

    private DurableSession(Path workspace, String id, Data initial) throws IOException {
        this.workspace = workspace.toRealPath();
        if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")) throw new IOException("Invalid session id");
        Path directory = safeDirectory(this.workspace);
        this.file = directory.resolve(id + ".json");
        Path lockFile = directory.resolve(id + ".lock");
        if (Files.isSymbolicLink(file) || Files.isSymbolicLink(lockFile)) throw new IOException("Session files cannot be links");
        lockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            lock = lockChannel.tryLock();
            if (lock == null) throw new IOException("Session is active in another process");
        } catch (IOException | OverlappingFileLockException failure) {
            lockChannel.close();
            throw new IOException("Cannot acquire session lock", failure);
        }
        try {
            if (initial == null) {
                JsonNode envelope = JSON.readTree(Files.readAllBytes(file));
                JsonNode payload = envelope.path("data");
                String expected = WorkspaceManifest.hash(JSON.writeValueAsBytes(payload));
                if (!expected.equals(envelope.path("sha256").asText())) throw new IOException("Session snapshot checksum mismatch");
                data = JSON.treeToValue(payload, Data.class);
                if (data.schemaVersion != 1 || !id.equals(data.id)) throw new IOException("Unsupported or mismatched session snapshot");
                if (!this.workspace.toString().equals(data.workspace)) throw new RecoveryBlockedException(Status.RECOVERY_REQUIRED, "Session belongs to a different real workspace");
            } else {
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Session already exists");
                data = initial;
                persist();
            }
        } catch (IOException | RuntimeException failure) {
            lock.release();
            lockChannel.close();
            throw failure;
        }
    }

    public static DurableSession create(Path workspace, String task, String systemPrompt, int maxRounds,
                                         List<ToolDefinition> tools, Map<String, String> runParameters) throws IOException {
        if (task == null || task.isBlank() || maxRounds < 1) throw new IOException("Task and positive round budget are required");
        Data initial = new Data();
        initial.id = UUID.randomUUID().toString();
        initial.workspace = workspace.toRealPath().toString();
        initial.task = task;
        initial.systemPrompt = systemPrompt;
        initial.maxRounds = maxRounds;
        initial.tools = sortedTools(tools);
        initial.runParameters = checkedParameters(runParameters);
        initial.manifest = WorkspaceManifest.capture(workspace);
        initial.history = new ArrayList<>(List.of(ChatMessage.system(systemPrompt), ChatMessage.user(task)));
        initial.auditHistory = new ArrayList<>(initial.history);
        return new DurableSession(workspace, initial.id, initial);
    }

    public static DurableSession open(Path workspace, String id) throws IOException {
        return new DurableSession(workspace, id, null);
    }

    public String id() { return data.id; }
    public String task() { return data.task; }
    public String systemPrompt() { return data.systemPrompt; }
    public int maxRounds() { return data.maxRounds; }
    public int roundsUsed() { return data.roundsUsed; }
    public List<ChatMessage> history() { return List.copyOf(data.history); }
    public List<ChatMessage> auditHistory() { return List.copyOf(data.auditHistory); }
    public List<AgentEvent> events() { return List.copyOf(data.events); }
    public List<Receipt> receipts() { return List.copyOf(data.receipts); }
    public List<ToolCall> pendingCalls() { return List.copyOf(data.pending); }
    public int pendingIndex() { return data.pendingIndex; }
    public String failureFingerprint() { return data.failureFingerprint; }
    public int identicalFailures() { return data.identicalFailures; }
    public LlmResponse unfinishedResponse() { return data.phase.equals("RESPONSE") ? data.response : null; }
    public LlmResponse lastResponse() { return data.response; }
    public List<ToolCall> skippedCalls() { return List.copyOf(data.skipped); }
    public SessionInfo status() {
        return new SessionInfo(id(), data.status, task(), roundsUsed(), maxRounds(), pendingIndex(),
                data.pending.size(), data.detail, data.exitReason);
    }

    /** For deterministic process-crash tests/demo only; not a production CLI option. */
    public DurableSession faultInjector(FaultInjector injector) { faults = injector; return this; }

    public void requireRunParameters(Map<String, String> current) throws IOException {
        if (!data.runParameters.equals(checkedParameters(current))) block(Status.RECOVERY_REQUIRED, "Non-key run parameters changed");
    }

    public void requireBinding(String task, String prompt, int maxRounds, List<ToolDefinition> tools) throws IOException {
        if (!data.task.equals(task) || !data.systemPrompt.equals(prompt) || data.maxRounds != maxRounds
                || !data.tools.equals(sortedTools(tools))) {
            block(Status.RECOVERY_REQUIRED, "Task, system prompt, round budget, or tool definitions changed");
        }
    }

    /** No model or tool calls occur here. An AFTER write can be proven directly. */
    public void prepareResume() throws IOException {
        if (data.status == Status.OUTCOME_UNKNOWN || data.status == Status.RECOVERY_REQUIRED) {
            throw new RecoveryBlockedException(data.status, data.detail);
        }
        Map<String, WorkspaceManifest.Entry> current = captureOrBlock();
        if (data.intent != null) {
            Intent intent = data.intent;
            if (intent.preDispatchFailure() != null) {
                if (!current.equals(intent.before())) block(Status.RECOVERY_REQUIRED, "Workspace changed after a proven pre-dispatch rejection");
                reconstruct(intent.preDispatchFailure(), current);
                data.detail = "Recovered a proven pre-dispatch rejection without executing the tool";
                persist();
                return;
            }
            if (!intent.call().name().equals("write_file") || intent.after() == null) {
                block(Status.OUTCOME_UNKNOWN, "Unreceipted " + intent.call().name() + " may already have produced side effects; it will not be replayed");
            }
            if (current.equals(intent.after())) {
                ToolExecution result = ToolExecution.success("recovered completed write_file "
                        + intent.call().arguments().path("path").asText() + " from exact AFTER source hashes");
                reconstruct(result, current);
                data.detail = "Recovered a proven completed local file replacement without re-executing it";
                persist();
            } else if (current.equals(intent.before())) {
                data.detail = "Exact BEFORE source hashes permit one deterministic write_file retry";
                persist();
            } else {
                block(Status.RECOVERY_REQUIRED, "Unreceipted write_file matches neither the complete BEFORE nor predicted AFTER manifest");
            }
        } else if (!current.equals(data.manifest)) {
            block(Status.RECOVERY_REQUIRED, "Workspace source files changed since the last checkpoint");
        }
    }

    public AgentResult terminalResult() {
        if (!data.phase.equals("TERMINAL")) return null;
        return new AgentResult(AgentResult.ExitReason.valueOf(data.exitReason), data.answer,
                data.roundsUsed, data.events, data.history);
    }

    public void beginRequest(int round, List<ChatMessage> history, List<AgentEvent> events) throws IOException {
        requireActive();
        requireCurrent();
        if (round != data.roundsUsed + 1 || round > data.maxRounds || data.pendingIndex < data.pending.size()) {
            throw new IOException("Invalid saved round transition");
        }
        data.roundsUsed = round; // A crash during a model request still consumes that budget slot.
        data.phase = "REQUEST";
        data.response = null;
        data.pending = new ArrayList<>();
        data.pendingIndex = 0;
        data.history = new ArrayList<>(history);
        data.events = new ArrayList<>(events);
        persist();
    }

    public void recordResponse(LlmResponse response, List<ChatMessage> history, List<AgentEvent> events) throws IOException {
        requireActive();
        requireCurrent();
        data.response = response;
        data.phase = "RESPONSE";
        data.pending = new ArrayList<>(response.toolCalls());
        data.pendingIndex = 0;
        data.history = new ArrayList<>(history);
        data.events = new ArrayList<>(events);
        data.auditHistory.add(ChatMessage.assistant(response.content(), response.toolCalls()));
        persist();
    }

    public ToolExecution beforeTool(int round, ToolCall call, List<AgentEvent> events, ToolExecution preDispatchFailure) throws IOException {
        requireActive();
        if (round != data.roundsUsed || data.pendingIndex >= data.pending.size()
                || !call.equals(data.pending.get(data.pendingIndex))) throw new IOException("Tool does not match the saved pending batch");
        Map<String, WorkspaceManifest.Entry> before = captureOrBlock();
        if (!before.equals(data.manifest)) block(Status.RECOVERY_REQUIRED, "Workspace changed before tool dispatch");
        Map<String, WorkspaceManifest.Entry> after = null;
        if (preDispatchFailure == null && call.name().equals("write_file") && call.arguments().path("path").isTextual()
                && call.arguments().path("content").isTextual()) {
            try {
                Path target = WorkspaceManifest.writeTarget(workspace, call.arguments().path("path").asText());
                try { after = WorkspaceManifest.afterWrite(workspace, before, target, call.arguments().path("content").asText()); }
                catch (IOException invalid) { preDispatchFailure = ToolExecution.failure("INVALID_ARGUMENTS", invalid.getMessage()); }
            } catch (IOException denied) {
                preDispatchFailure = ToolExecution.failure("POLICY_DENIED", denied.getMessage());
            } catch (IllegalArgumentException invalid) {
                preDispatchFailure = ToolExecution.failure("INVALID_ARGUMENTS", invalid.getMessage());
            }
        }
        data.intent = new Intent(round, data.pendingIndex, call, before, after, preDispatchFailure);
        data.events = new ArrayList<>(events);
        persist();
        faults.at(FaultPoint.AFTER_INTENT, call);
        return preDispatchFailure;
    }

    public void afterTool(ToolExecution execution, List<ChatMessage> history, List<AgentEvent> events,
                          String failureFingerprint, int identicalFailures) throws IOException {
        if (data.intent == null) throw new IOException("Tool receipt lacks an intent");
        ToolCall call = data.intent.call();
        faults.at(FaultPoint.AFTER_EFFECT, call);
        Map<String, WorkspaceManifest.Entry> after = captureOrBlock();
        Intent intent = data.intent;
        boolean pureLocal = List.of("read_file", "list_directory", "glob_files", "grep_code").contains(call.name());
        if ((intent.preDispatchFailure() != null || pureLocal) && !after.equals(intent.before())) {
            data.status = Status.RECOVERY_REQUIRED;
            data.detail = "Workspace drifted during a proven pre-dispatch rejection or pure read";
        }
        if (call.name().equals("write_file") && intent.after() != null
                && (execution.success() ? !after.equals(intent.after())
                : !after.equals(intent.before()) && !after.equals(intent.after()))) {
            data.status = Status.RECOVERY_REQUIRED;
            data.detail = "write_file result does not match its complete predicted source manifest";
        }
        // A failed command/MCP call can have side effects even when a receipt exists.
        // Unknown tools are the one proven pre-dispatch failure (registry lookup).
        boolean registered = data.tools.stream().anyMatch(tool -> tool.name().equals(call.name()));
        if (!execution.success() && !call.name().equals("write_file") && !pureLocal && registered
                && intent.preDispatchFailure() == null) {
            data.status = Status.OUTCOME_UNKNOWN;
            data.detail = "Failed " + call.name() + " may have side effects; failure is not permission to replay it";
        }
        // The receipt and any required stop status share ONE atomic commit.
        finishTool(execution, history, events, failureFingerprint, identicalFailures, false, after);
        faults.at(FaultPoint.AFTER_RECEIPT, call);
        if (data.status != Status.ACTIVE) throw new RecoveryBlockedException(data.status, data.detail);
    }

    public void recordTerminal(AgentResult result) throws IOException {
        data.history = new ArrayList<>(result.history());
        data.events = new ArrayList<>(result.events());
        data.roundsUsed = result.rounds();
        data.answer = result.answer();
        data.exitReason = result.exitReason().name();
        data.skipped = new ArrayList<>(data.pending.subList(data.pendingIndex, data.pending.size()));
        data.pending = new ArrayList<>();
        data.pendingIndex = 0;
        data.intent = null;
        data.status = result.loopCompleted() ? Status.LOOP_ENDED : Status.FAILED;
        data.phase = "TERMINAL";
        persist();
    }

    private void finishTool(ToolExecution execution, List<ChatMessage> history, List<AgentEvent> events,
                            String fingerprint, int count, boolean reconstructed,
                            Map<String, WorkspaceManifest.Entry> after) throws IOException {
        Intent intent = data.intent;
        data.receipts.add(new Receipt(intent.round(), intent.index(), intent.call(), execution, reconstructed, after));
        data.history = new ArrayList<>(history);
        data.auditHistory.add(ChatMessage.tool(intent.call().id(), execution.toModelText()));
        data.events = new ArrayList<>(events);
        data.failureFingerprint = fingerprint;
        data.identicalFailures = count;
        data.manifest = new TreeMap<>(after);
        data.pendingIndex++;
        data.intent = null;
        if (data.pendingIndex == data.pending.size()) data.phase = "READY";
        persist();
    }

    private void reconstruct(ToolExecution execution, Map<String, WorkspaceManifest.Entry> current) throws IOException {
        Intent intent = data.intent;
        List<ChatMessage> history = new ArrayList<>(data.history);
        history.add(ChatMessage.tool(intent.call().id(), execution.toModelText()));
        List<AgentEvent> events = new ArrayList<>(data.events);
        events.add(new AgentEvent(AgentEvent.Type.TOOL_RESULT, intent.round(), intent.call().name(),
                execution.toModelText(), execution.success(), events.size() + 1L, "",
                "/" + intent.round() + "/" + intent.index()));
        String fingerprint = execution.success() ? null : intent.call().name() + "|" + intent.call().arguments() + "|" + execution.errorCode();
        int failures = execution.success() ? 0 : fingerprint.equals(data.failureFingerprint) ? data.identicalFailures + 1 : 1;
        finishTool(execution, history, events, fingerprint, failures, true, current);
    }

    private void requireActive() throws IOException {
        if (data.status != Status.ACTIVE) throw new RecoveryBlockedException(data.status, data.detail);
    }
    private void requireCurrent() throws IOException {
        if (!captureOrBlock().equals(data.manifest)) block(Status.RECOVERY_REQUIRED, "Workspace drifted between checkpoints");
    }
    private Map<String, WorkspaceManifest.Entry> captureOrBlock() throws IOException {
        try { return WorkspaceManifest.capture(workspace); }
        catch (IOException invalid) { block(Status.RECOVERY_REQUIRED, invalid.getMessage()); return Map.of(); }
    }
    private void block(Status status, String detail) throws IOException {
        data.status = status;
        data.detail = detail;
        persist();
        throw new RecoveryBlockedException(status, detail);
    }

    private void persist() throws IOException {
        data.revision++;
        JsonNode payload = JSON.valueToTree(data);
        byte[] payloadBytes = JSON.writeValueAsBytes(payload);
        ObjectNode envelope = JSON.createObjectNode();
        envelope.set("data", payload);
        envelope.put("sha256", WorkspaceManifest.hash(payloadBytes));
        byte[] bytes = JSON.writeValueAsBytes(envelope);
        Path temporary = Files.createTempFile(file.getParent(), id() + "-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static Path safeDirectory(Path workspace) throws IOException {
        Path state = workspace.resolve(".you-agent");
        Path sessions = state.resolve("sessions");
        for (Path path : List.of(state, sessions)) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(path) || !path.toRealPath().equals(path.toAbsolutePath().normalize()))) {
                throw new IOException("Session directory cannot be a link or redirected path");
            }
            Files.createDirectories(path);
        }
        return sessions;
    }

    private static List<ToolDefinition> sortedTools(List<ToolDefinition> tools) {
        return tools.stream().sorted(Comparator.comparing(ToolDefinition::name)).toList();
    }

    private static Map<String, String> checkedParameters(Map<String, String> parameters) throws IOException {
        for (String name : parameters.keySet()) {
            String lower = name.toLowerCase();
            if (lower.contains("key") || lower.contains("secret") || lower.contains("password")
                    || lower.contains("credential") || lower.contains("authorization")) {
                throw new IOException("Credential fields must not be stored in session run parameters");
            }
        }
        return new TreeMap<>(parameters);
    }

    @Override public void close() throws IOException {
        try { lock.release(); } finally { lockChannel.close(); }
    }
}
