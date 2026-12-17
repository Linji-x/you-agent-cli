package dev.youagent.repair;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/** Curated inputs only. The model and HTTP clients receive the public View, never the grading data. */
public record RepairTask(String id, String title, String origin, List<String> params, String contract,
                         String buggy, List<Example> visible, List<Example> heldOut) {
    public record Example(List<Integer> values, boolean expected) {
        public Example { values = List.copyOf(values); }
    }

    public record View(String id, String title, String origin, List<String> params, String contract,
                       String buggy, List<Example> visible, int extraChecks) {}

    public RepairTask {
        params = List.copyOf(params);
        visible = List.copyOf(visible);
        heldOut = List.copyOf(heldOut);
        int arity = params.size();
        if (arity < 1 || arity > 6 || params.stream().distinct().count() != arity
                || params.stream().anyMatch(p -> !p.matches("[a-z][a-zA-Z0-9]{0,29}"))
                || visible.isEmpty() || heldOut.isEmpty()
                || java.util.stream.Stream.concat(visible.stream(), heldOut.stream())
                        .anyMatch(example -> example.values().size() != arity)) {
            throw new IllegalArgumentException("invalid repair task " + id);
        }
    }

    public View view() {
        return new View(id, title, origin, params, contract, buggy, visible, heldOut.size());
    }

    public static final List<RepairTask> ALL = load();

    public static RepairTask find(String id) {
        return ALL.stream().filter(task -> task.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown task"));
    }

    public static byte[] dataset() {
        try (var input = Objects.requireNonNull(RepairTask.class.getResourceAsStream("/repair/tasks.json"))) {
            return input.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("cannot load repair tasks", e);
        }
    }

    private static List<RepairTask> load() {
        try {
            List<RepairTask> tasks = new ObjectMapper().readValue(dataset(), new TypeReference<>() {});
            if (tasks.stream().map(RepairTask::id).distinct().count() != tasks.size())
                throw new IllegalStateException("duplicate repair id");
            return List.copyOf(tasks);
        } catch (IOException e) {
            throw new IllegalStateException("invalid repair dataset", e);
        }
    }
}
