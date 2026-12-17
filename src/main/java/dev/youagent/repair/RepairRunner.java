package dev.youagent.repair;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.youagent.agent.AgentEvent;
import dev.youagent.agent.AgentResult;
import dev.youagent.agent.EventTrace;
import dev.youagent.agent.ReActAgent;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolCall;
import dev.youagent.tool.Schema;
import dev.youagent.tool.Tool;
import dev.youagent.tool.ToolContext;
import dev.youagent.tool.ToolExecution;
import dev.youagent.tool.ToolRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** A restricted ReAct policy. Only propose_guard is registered, even in local-model mode. */
public final class RepairRunner {
    public static final int BUDGET = 3;
    public record Proposal(String expression, int promptTokens, int generatedTokens, long durationMs) {
        public Proposal {
            if (expression == null || expression.length() > 512 || promptTokens < 0 || generatedTokens < 0 || durationMs < 0)
                throw new IllegalArgumentException("invalid proposal");
        }
        public static Proposal scripted(String expression) { return new Proposal(expression, 0, 0, 0); }
    }
    public record Observation(String expression, String feedback) {}
    public record Request(String contract, List<String> params, String buggy, List<Observation> history, int seed) {}
    @FunctionalInterface public interface Model {
        Proposal generate(Request request) throws IOException;
    }
    public record Attempt(Proposal proposal, GuardCheck visible) {}
    public record Result(String task, int seed, String feedback, AgentResult.ExitReason exit,
                         List<Proposal> generations, List<Attempt> attempts, GuardCheck initial, GuardCheck first, GuardCheck last,
                         boolean accepted, long elapsedMs, BoundaryOracle audit) {
        public int calls() { return generations.size(); }
    }

    private RepairRunner() {}

    public static Result run(RepairTask task, int seed, Model model, boolean detailed,
                             BooleanSupplier cancelled, Consumer<AgentEvent> observer) {
        return run(task, seed, model, detailed, cancelled, observer, true);
    }

    /** guard-v1 is frozen for historical comparisons. Service runs additionally audit passing patches. */
    static Result run(RepairTask task, int seed, Model model, boolean detailed,
                      BooleanSupplier cancelled, Consumer<AgentEvent> observer, boolean auditEnabled) {
        long start = System.nanoTime();
        var tool = new PatchTool(task, detailed);
        var generations = new ArrayList<Proposal>();
        ToolRegistry tools = new ToolRegistry(new ToolContext(Path.of("."), Duration.ofSeconds(1)));
        tools.register(tool);
        LlmClient adapter = (messages, definitions) -> {
            var history = new ArrayList<Observation>();
            for (int i = 2; i + 1 < messages.size(); i += 2) {
                var call = messages.get(i).toolCalls().get(0);
                history.add(new Observation(call.arguments().path("expression").asText(), messages.get(i + 1).content()));
            }
            Request request = new Request(task.contract(), task.params(), task.buggy(), List.copyOf(history), seed + history.size());
            Proposal proposal = model.generate(request);
            generations.add(proposal);
            tool.current = proposal;
            if (proposal.expression().isBlank()) return new LlmResponse("Stop without patch", List.of(), LlmResponse.FinishReason.STOP);
            var args = JsonNodeFactory.instance.objectNode().put("expression", proposal.expression());
            return new LlmResponse("", List.of(new ToolCall("p" + (history.size() + 1), tool.name(), args)),
                    LlmResponse.FinishReason.TOOL_CALLS);
        };
        GuardCheck original = GuardCheck.evaluate(task, task.buggy(), false);
        var agent = new ReActAgent(adapter, tools, BUDGET, "Repair the Java guard using propose_guard.",
                cancelled, null, task.id(), new EventTrace(observer));
        var loop = agent.runUntil(task.contract(), tool::passes);
        if (tool.failure != null) throw tool.failure;
        var attempts = List.copyOf(tool.attempts);
        GuardCheck first = null;
        GuardCheck last = null;
        if (!attempts.isEmpty() && loop.exitReason() != AgentResult.ExitReason.CANCELLED && !cancelled.getAsBoolean()) {
            // Held-out checks start only after the model has no more opportunities to edit.
            first = GuardCheck.evaluate(task, attempts.get(0).proposal().expression(), true);
            last = attempts.size() == 1 ? first
                    : GuardCheck.evaluate(task, attempts.get(attempts.size() - 1).proposal().expression(), true);
        }
        boolean accepted = loop.exitReason() == AgentResult.ExitReason.TOOL_CONDITION
                && !original.ok() && last != null && last.ok() && !cancelled.getAsBoolean();
        BoundaryOracle audit = accepted && auditEnabled
                ? BoundaryOracle.check(task, attempts.get(attempts.size() - 1).proposal().expression()) : null;
        if (audit != null) accepted = audit.passed() && !cancelled.getAsBoolean();
        return new Result(task.id(), seed, detailed ? "counterexample" : "binary", loop.exitReason(),
                List.copyOf(generations), attempts, original, first, last, accepted, (System.nanoTime() - start) / 1_000_000, audit);
    }

    private static final class PatchTool implements Tool {
        final RepairTask task;
        final boolean detailed;
        final List<Attempt> attempts = new ArrayList<>();
        Proposal current;
        RuntimeException failure;

        PatchTool(RepairTask task, boolean detailed) { this.task = task; this.detailed = detailed; }

        public String name() { return "propose_guard"; }
        public String description() { return "Compile the replacement predicate and run public tests."; }
        public ObjectNode inputSchema() {
            return Schema.requiredString(Schema.object(), "expression", "Boolean expression over declared int parameters");
        }
        public ToolExecution execute(JsonNode args, ToolContext context) {
            GuardCheck check;
            try {
                check = GuardCheck.evaluate(task, args.path("expression").asText(), false);
            } catch (RuntimeException infrastructureFailure) {
                failure = infrastructureFailure;
                throw infrastructureFailure;
            }
            attempts.add(new Attempt(current, check));
            if (check.ok()) return ToolExecution.success("Public tests passed.");
            return ToolExecution.failure("REJECTED", detailed ? check.detail() : "Attempt failed.");
        }
        boolean passes() {
            return failure != null || (!attempts.isEmpty() && attempts.get(attempts.size() - 1).visible().ok());
        }
    }
}
