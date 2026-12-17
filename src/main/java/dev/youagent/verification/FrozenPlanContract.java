package dev.youagent.verification;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.plan.ExecutionPlan;
import dev.youagent.plan.PlanTask;
import dev.youagent.tool.WorkspaceGuard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A caller-authored task graph and independent verifier, frozen before workers run.
 * Loaded JSON supports exact UTF-8 artifact checks; it does not execute candidate-authored tests.
 */
public final class FrozenPlanContract implements TaskVerifier {
    private final String objective;
    private final List<PlanTask> tasks;
    private final Map<String, PlanTask> tasksById;
    private final TaskVerifier verifier;
    private final Path contractPath;
    private final byte[] contractBytes;

    private FrozenPlanContract(String objective, List<PlanTask> tasks, TaskVerifier verifier,
                               Path contractPath, byte[] contractBytes) {
        if (objective == null || objective.isBlank()) {
            throw new IllegalArgumentException("frozen objective must not be blank");
        }
        if (tasks == null || tasks.isEmpty()) {
            throw new IllegalArgumentException("frozen plan must contain at least one task");
        }
        this.objective = objective;
        this.tasks = tasks.stream().map(task -> new PlanTask(task.id(), task.description(),
                task.dependsOn(), task.toolName(), task.arguments().deepCopy(), task.parallelSafe(),
                task.exclusiveResources())).toList();
        new ExecutionPlan(this.tasks);
        Map<String, PlanTask> indexed = new LinkedHashMap<>();
        this.tasks.forEach(task -> indexed.put(task.id(), task));
        this.tasksById = Collections.unmodifiableMap(indexed);
        this.verifier = Objects.requireNonNull(verifier, "a frozen plan requires a caller-owned verifier");
        this.contractPath = contractPath;
        this.contractBytes = contractBytes == null ? null : contractBytes.clone();
    }

    /**
     * The caller owns the callback's frozen assertions and their integrity. Assertions must remain true
     * in the final workspace, not describe a transient stage; they may be invoked more than once.
     */
    public static FrozenPlanContract of(String objective, List<PlanTask> tasks, TaskVerifier verifier) {
        return new FrozenPlanContract(objective, tasks, verifier, null, null);
    }

    public static FrozenPlanContract load(Path contractPath, Path workspace) throws IOException {
        Path source = contractPath.toAbsolutePath().normalize();
        byte[] bytes = Files.readAllBytes(source);
        ObjectMapper mapper = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        JsonNode root = mapper.readTree(bytes);
        requireObject(root, "contract");
        requireFields(root, Set.of("schemaVersion", "objective", "tasks"), "contract");
        JsonNode version = root.path("schemaVersion");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() != 1) {
            throw new IOException("contract schemaVersion must be 1");
        }
        String objective = text(root, "objective", false);
        JsonNode taskNodes = root.path("tasks");
        if (!taskNodes.isArray() || taskNodes.isEmpty()) {
            throw new IOException("contract tasks must be a nonempty array");
        }
        Path workspaceRoot = workspace.toRealPath();
        if (!Files.isDirectory(workspaceRoot)) {
            throw new IOException("contract workspace must be a directory");
        }
        WorkspaceGuard guard = new WorkspaceGuard(workspaceRoot);
        List<PlanTask> tasks = new ArrayList<>();
        Map<String, List<FileTextEquals>> checksByTask = new LinkedHashMap<>();
        try {
            for (JsonNode node : taskNodes) {
                requireObject(node, "task");
                requireFields(node, Set.of("id", "description", "dependsOn", "checks",
                        "parallelSafe", "exclusiveResources"), "task");
                String id = text(node, "id", false);
                String description = text(node, "description", false);
                List<String> dependencies = strings(node.path("dependsOn"), "dependsOn", true);
                boolean parallelSafe = false;
                if (node.has("parallelSafe")) {
                    if (!node.path("parallelSafe").isBoolean()) {
                        throw new IOException("parallelSafe must be a boolean");
                    }
                    parallelSafe = node.path("parallelSafe").booleanValue();
                }
                List<String> resources = node.has("exclusiveResources")
                        ? strings(node.path("exclusiveResources"), "exclusiveResources", true) : List.of();
                PlanTask task = new PlanTask(id, description, dependencies, "", mapper.createObjectNode(),
                        parallelSafe, resources);
                JsonNode checkNodes = node.path("checks");
                if (!checkNodes.isArray() || checkNodes.isEmpty()) {
                    throw new IOException("task " + id + " requires nonempty independent checks");
                }
                List<FileTextEquals> checks = new ArrayList<>();
                for (JsonNode check : checkNodes) {
                    requireObject(check, "check");
                    requireFields(check, Set.of("type", "path", "expected"), "check");
                    String type = text(check, "type", false);
                    if (!type.equals("file_text_equals")) {
                        throw new IOException("unsupported frozen check type: " + type);
                    }
                    String path = text(check, "path", false);
                    if (path.startsWith("/") || path.startsWith("\\") || path.matches("^[A-Za-z]:.*")
                            || Path.of(path).isAbsolute()) {
                        throw new IOException("artifact check path must be relative to the workspace");
                    }
                    guard.resolve(path);
                    checks.add(new FileTextEquals(path, text(check, "expected", true)));
                }
                tasks.add(task);
                if (checksByTask.putIfAbsent(id, List.copyOf(checks)) != null) {
                    throw new IOException("duplicate task id: " + id);
                }
            }
            Map<String, List<FileTextEquals>> frozenChecks = Collections.unmodifiableMap(checksByTask);
            TaskVerifier verifier = task -> {
                List<FileTextEquals> checks = frozenChecks.get(task.id());
                if (checks == null || checks.isEmpty()) {
                    return VerificationResult.fail("required independent checks are missing for " + task.id());
                }
                List<String> evidence = new ArrayList<>();
                for (FileTextEquals check : checks) {
                    VerificationResult result = check.verify(guard);
                    if (!result.passed()) {
                        return result;
                    }
                    evidence.add(result.detail());
                }
                return VerificationResult.pass(String.join("; ", evidence));
            };
            return new FrozenPlanContract(objective, tasks, verifier, source, bytes);
        } catch (IllegalArgumentException | SecurityException invalid) {
            throw new IOException("invalid frozen contract: " + invalid.getMessage(), invalid);
        }
    }

    public String objective() {
        return objective;
    }

    public List<PlanTask> tasks() {
        return tasks;
    }

    /** Refuse a caller contract that was modified or removed after loading. */
    public void assertUnchanged() throws IOException {
        if (contractPath != null && !Arrays.equals(contractBytes, Files.readAllBytes(contractPath))) {
            throw new IOException("frozen plan contract changed after loading");
        }
    }

    @Override
    public VerificationResult verify(PlanTask task) throws Exception {
        assertUnchanged();
        if (!task.equals(tasksById.get(task.id()))) {
            return VerificationResult.fail("task does not match the caller's frozen graph: " + task.id());
        }
        VerificationResult result = verifier.verify(task);
        assertUnchanged();
        return result == null ? VerificationResult.fail("required verifier returned no result") : result;
    }

    private record FileTextEquals(String path, String expected) {
        VerificationResult verify(WorkspaceGuard guard) {
            try {
                Path artifact = guard.resolve(path);
                if (!Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)) {
                    return VerificationResult.fail("required regular artifact is missing: " + path);
                }
                String actual = Files.readString(artifact, StandardCharsets.UTF_8);
                if (!actual.equals(expected)) {
                    return VerificationResult.fail("file_text_equals failed: " + path);
                }
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(actual.getBytes(StandardCharsets.UTF_8)));
                return VerificationResult.pass("file_text_equals passed: " + path + " (sha256=" + digest + ")");
            } catch (IOException | IllegalArgumentException | SecurityException failure) {
                return VerificationResult.fail("artifact check failed for " + path + ": " + failure.getMessage());
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }
    }

    private static void requireObject(JsonNode node, String name) throws IOException {
        if (node == null || !node.isObject()) {
            throw new IOException(name + " must be an object");
        }
    }

    private static void requireFields(JsonNode node, Set<String> allowed, String name) throws IOException {
        var fields = node.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                throw new IOException("unknown " + name + " field: " + field);
            }
        }
    }

    private static String text(JsonNode node, String field, boolean allowEmpty) throws IOException {
        JsonNode value = node.path(field);
        if (!value.isTextual() || (!allowEmpty && value.textValue().isBlank())) {
            throw new IOException(field + " must be " + (allowEmpty ? "a string" : "a nonblank string"));
        }
        return value.textValue();
    }

    private static List<String> strings(JsonNode node, String name, boolean allowEmpty) throws IOException {
        if (!node.isArray() || (!allowEmpty && node.isEmpty())) {
            throw new IOException(name + " must be an array");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode value : node) {
            if (!value.isTextual() || value.textValue().isBlank()) {
                throw new IOException(name + " entries must be nonblank strings");
            }
            result.add(value.textValue());
        }
        return List.copyOf(result);
    }
}
