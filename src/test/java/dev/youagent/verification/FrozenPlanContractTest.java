package dev.youagent.verification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.youagent.plan.PlanTask;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrozenPlanContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void checksCurrentUtf8ArtifactIndependentlyAndRequiresExactText(@TempDir Path workspace) throws Exception {
        Path source = save(workspace, document("result.txt", "用户\n"));
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        assertEquals("Create artifact", contract.objective());
        assertFalse(contract.verify(contract.tasks().get(0)).passed());

        Files.writeString(workspace.resolve("result.txt"), "用户\n");
        VerificationResult correct = contract.verify(contract.tasks().get(0));
        assertTrue(correct.passed());
        assertTrue(correct.detail().contains("sha256="));

        Files.writeString(workspace.resolve("result.txt"), "prefix 用户\n suffix");
        assertFalse(contract.verify(contract.tasks().get(0)).passed());
    }

    @Test
    void missingChecksAndUnknownCheckTypesFailBeforeExecution(@TempDir Path workspace) throws Exception {
        ObjectNode missing = document("result.txt", "ok");
        ((ObjectNode) missing.path("tasks").get(0)).remove("checks");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, missing), workspace));

        ObjectNode unknown = document("result.txt", "ok");
        ((ObjectNode) unknown.path("tasks").get(0).path("checks").get(0)).put("type", "worker_said_done");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, unknown), workspace));

        ObjectNode empty = document("result.txt", "ok");
        ((ObjectNode) empty.path("tasks").get(0)).putArray("checks");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, empty), workspace));
    }

    @Test
    void invalidGraphIsRejectedAtLoad(@TempDir Path workspace) throws Exception {
        ObjectNode selfDependent = document("result.txt", "ok");
        ((ObjectNode) selfDependent.path("tasks").get(0)).putArray("dependsOn").add("create");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, selfDependent), workspace));

        ObjectNode unknownDependency = document("result.txt", "ok");
        ((ObjectNode) unknownDependency.path("tasks").get(0)).putArray("dependsOn").add("unknown");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, unknownDependency), workspace));
    }

    @Test
    void unknownFieldsAndCoercedSchemaValuesAreRejected(@TempDir Path workspace) throws Exception {
        ObjectNode unknown = document("result.txt", "ok").put("approvedByPlanner", true);
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, unknown), workspace));

        ObjectNode version = document("result.txt", "ok").put("schemaVersion", "1");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, version), workspace));

        ObjectNode booleanValue = document("result.txt", "ok");
        ((ObjectNode) booleanValue.path("tasks").get(0)).put("parallelSafe", "true");
        assertThrows(IOException.class, () -> FrozenPlanContract.load(save(workspace, booleanValue), workspace));
    }

    @Test
    void duplicateJsonKeysCannotSilentlyOverrideFrozenRules(@TempDir Path workspace) throws Exception {
        Path source = workspace.resolve("contract.json");
        Files.writeString(source, mapper.writeValueAsString(document("result.txt", "ok"))
                .replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"));
        assertThrows(IOException.class, () -> FrozenPlanContract.load(source, workspace));
    }

    @Test
    void artifactPathsMustStayWithinWorkspace(@TempDir Path workspace) throws Exception {
        assertThrows(IOException.class, () -> FrozenPlanContract.load(
                save(workspace, document("../outside.txt", "ok")), workspace));
        assertThrows(IOException.class, () -> FrozenPlanContract.load(
                save(workspace, document(workspace.resolve("result.txt").toString(), "ok")), workspace));
    }

    @Test
    void symlinkCreatedAfterLoadingCannotReadOutsideWorkspace(@TempDir Path root) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path source = save(workspace, document("result.txt", "ok"));
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        Path outside = root.resolve("outside.txt");
        Files.writeString(outside, "ok");
        try {
            Files.createSymbolicLink(workspace.resolve("result.txt"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assumptions.assumeTrue(false, "platform does not permit creating symlinks: " + unavailable);
        }
        assertFalse(contract.verify(contract.tasks().get(0)).passed());
    }

    @Test
    void frozenContractMutationOrRemovalInvalidatesVerification(@TempDir Path workspace) throws Exception {
        Path source = save(workspace, document("result.txt", "ok"));
        FrozenPlanContract contract = FrozenPlanContract.load(source, workspace);
        Files.writeString(workspace.resolve("result.txt"), "ok");
        assertTrue(contract.verify(contract.tasks().get(0)).passed());

        Files.writeString(source, Files.readString(source) + "\n");
        assertThrows(IOException.class, () -> contract.verify(contract.tasks().get(0)));
        Files.delete(source);
        assertThrows(IOException.class, contract::assertUnchanged);
    }

    @Test
    void callerCallbackCannotAuthorizeTaskOutsideFrozenGraph() throws Exception {
        PlanTask task = new PlanTask("create", "Create artifact", List.of(), "", null);
        FrozenPlanContract contract = FrozenPlanContract.of("Create artifact", List.of(task),
                ignored -> VerificationResult.pass("caller-owned deterministic check"));
        assertTrue(contract.verify(task).passed());
        assertFalse(contract.verify(new PlanTask("other", "other", List.of(), "", null)).passed());
        assertFalse(contract.verify(new PlanTask("create", "Changed task", List.of(), "", null)).passed());
    }

    private ObjectNode document(String path, String expected) {
        ObjectNode root = mapper.createObjectNode().put("schemaVersion", 1).put("objective", "Create artifact");
        ObjectNode task = root.putArray("tasks").addObject().put("id", "create").put("description", "Create artifact");
        task.putArray("dependsOn");
        task.putArray("checks").addObject().put("type", "file_text_equals").put("path", path).put("expected", expected);
        return root;
    }

    private Path save(Path workspace, ObjectNode document) throws IOException {
        Path path = workspace.resolve("contract.json");
        Files.writeString(path, mapper.writeValueAsString(document));
        return path;
    }
}
