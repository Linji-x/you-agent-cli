package dev.youagent.agent;

import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolCall;
import dev.youagent.memory.ContextCompactor;
import dev.youagent.recovery.DurableSession;
import dev.youagent.tool.ToolExecution;
import dev.youagent.tool.ToolRegistry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

public final class ReActAgent {
    private final LlmClient client;
    private final ToolRegistry tools;
    private final int maxRounds;
    private final String systemPrompt;
    private final BooleanSupplier cancelled;
    private final ContextCompactor compactor;
    private final String nodeId;
    private final EventTrace sharedTrace;

    public ReActAgent(LlmClient client, ToolRegistry tools, int maxRounds, String systemPrompt) {
        this(client, tools, maxRounds, systemPrompt, () -> false, null);
    }

    public ReActAgent(LlmClient client, ToolRegistry tools, int maxRounds, String systemPrompt,
                      BooleanSupplier cancelled) {
        this(client, tools, maxRounds, systemPrompt, cancelled, null);
    }

    public ReActAgent(LlmClient client, ToolRegistry tools, int maxRounds, String systemPrompt,
                      BooleanSupplier cancelled, ContextCompactor compactor) {
        this(client, tools, maxRounds, systemPrompt, cancelled, compactor, "", null);
    }

    public ReActAgent(LlmClient client, ToolRegistry tools, int maxRounds, String systemPrompt,
                      BooleanSupplier cancelled, ContextCompactor compactor, String nodeId, EventTrace trace) {
        if (maxRounds < 1) {
            throw new IllegalArgumentException("maxRounds must be positive");
        }
        this.client = client;
        this.tools = tools;
        this.maxRounds = maxRounds;
        this.systemPrompt = systemPrompt;
        this.cancelled = cancelled;
        this.compactor = compactor;
        this.nodeId = nodeId;
        this.sharedTrace = trace;
    }

    public AgentResult run(String task) {
        return runUntil(task, () -> false);
    }

    /** Optional host stop after a complete tool batch. This does not attest to task success. */
    public AgentResult runUntil(String task, BooleanSupplier stopAfterBatch) {
        try {
            return runInternal(task, null, stopAfterBatch);
        } catch (IOException impossibleWithoutSession) {
            throw new IllegalStateException(impossibleWithoutSession);
        }
    }

    /** Start a saved single task. Existing checkpoints require resume(session). */
    public AgentResult run(String task, DurableSession session) throws IOException {
        session.requireBinding(task, systemPrompt, maxRounds, tools.definitions());
        if (session.roundsUsed() != 0) throw new IOException("Use resume for an existing session");
        session.prepareResume();
        return runInternal(task, session);
    }

    /** Continue the saved batch/history/budget; no unknown tool is replayed. */
    public AgentResult resume(DurableSession session) throws IOException {
        session.requireBinding(session.task(), systemPrompt, maxRounds, tools.definitions());
        session.prepareResume();
        AgentResult terminal = session.terminalResult();
        return terminal != null ? terminal : runInternal(session.task(), session);
    }

    private final class RunState {
        final List<ChatMessage> history = new ArrayList<>();
        final List<AgentEvent> events = new ArrayList<>();
        String failureFingerprint;
        int identicalFailures;

        void emit(AgentEvent event) { emit(event, ""); }

        void emit(AgentEvent event, String invocation) {
            events.add(sharedTrace == null
                    ? event.stamp(events.size() + 1L, nodeId, invocation)
                    : sharedTrace.record(event, nodeId, invocation));
        }
    }

    private AgentResult runInternal(String task, DurableSession session) throws IOException {
        return runInternal(task, session, () -> false);
    }

    private AgentResult runInternal(String task, DurableSession session, BooleanSupplier stopAfterBatch) throws IOException {
        RunState state = new RunState();
        int roundsUsed = 0;
        if (session == null) {
            state.history.add(ChatMessage.system(systemPrompt));
            state.history.add(ChatMessage.user(task));
        } else {
            state.history.addAll(session.history());
            state.events.addAll(session.events());
            state.failureFingerprint = session.failureFingerprint();
            state.identicalFailures = session.identicalFailures();
            roundsUsed = session.roundsUsed();
            if (cancelled.getAsBoolean()) {
                return terminate(AgentResult.ExitReason.CANCELLED, "Task cancelled", roundsUsed, state, session);
            }
            if (state.identicalFailures >= 3) {
                return terminate(AgentResult.ExitReason.REPEATED_FAILURE,
                        "Stopped after three identical failed tool calls", roundsUsed, state, session);
            }
            LlmResponse savedResponse = session.unfinishedResponse();
            if (savedResponse != null && savedResponse.toolCalls().isEmpty()) {
                return finishResponse(savedResponse, roundsUsed, state, session);
            }
            if (session.pendingIndex() < session.pendingCalls().size()) {
                AgentResult stopped = executeCalls(session.pendingCalls(), session.pendingIndex(),
                        roundsUsed, state, session);
                if (stopped != null) return stopped;
            }
            if (session.lastResponse() != null && session.lastResponse().finishReason() == LlmResponse.FinishReason.LENGTH) {
                return terminate(AgentResult.ExitReason.LENGTH_LIMIT, session.lastResponse().content(), roundsUsed, state, session);
            }
        }

        for (int round = roundsUsed + 1; round <= maxRounds; round++) {
            if (cancelled.getAsBoolean()) {
                return terminate(AgentResult.ExitReason.CANCELLED, "Task cancelled", round - 1, state, session);
            }
            if (compactor != null) {
                ContextCompactor.CompressionResult compression = compactor.compactIfNeeded(state.history);
                if (!compression.messages().equals(state.history)) {
                    state.history.clear();
                    state.history.addAll(compression.messages());
                }
                if (compression.compressed()) {
                    state.emit(new AgentEvent(AgentEvent.Type.CONTEXT_COMPACTED, round, "context",
                            compression.tokensBefore() + " -> " + compression.tokensAfter() + " estimated tokens", true));
                }
            }
            state.emit(new AgentEvent(AgentEvent.Type.MODEL_REQUEST, round, "llm", "history=" + state.history.size(), true));
            if (session != null) session.beginRequest(round, state.history, state.events);
            LlmResponse response;
            try {
                response = client.complete(List.copyOf(state.history), tools.definitions());
            } catch (IOException | RuntimeException failure) {
                String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
                return terminate(AgentResult.ExitReason.CLIENT_ERROR, message, round, state, session);
            }
            state.emit(new AgentEvent(AgentEvent.Type.MODEL_RESPONSE, round, "llm",
                    "tool_calls=" + response.toolCalls().size(), true));
            state.history.add(ChatMessage.assistant(response.content(), response.toolCalls()));
            if (session != null) session.recordResponse(response, state.history, state.events);

            if (cancelled.getAsBoolean()) {
                return terminate(AgentResult.ExitReason.CANCELLED, "Task cancelled", round, state, session);
            }
            if (response.toolCalls().isEmpty()) {
                return finishResponse(response, round, state, session);
            }
            AgentResult stopped = executeCalls(response.toolCalls(), 0, round, state, session);
            if (stopped != null) return stopped;
            if (response.finishReason() == LlmResponse.FinishReason.LENGTH) {
                return terminate(AgentResult.ExitReason.LENGTH_LIMIT, response.content(), round, state, session);
            }
            if (cancelled.getAsBoolean()) {
                return terminate(AgentResult.ExitReason.CANCELLED, "Task cancelled", round, state, session);
            }
            if (stopAfterBatch.getAsBoolean()) {
                return terminate(AgentResult.ExitReason.TOOL_CONDITION, "Tool condition reached", round, state, session);
            }
        }
        return terminate(AgentResult.ExitReason.MAX_ROUNDS,
                "Stopped after reaching maxRounds=" + maxRounds, maxRounds, state, session);
    }

    private AgentResult executeCalls(List<ToolCall> calls, int first, int round,
                                     RunState state, DurableSession session) throws IOException {
        for (int index = first; index < calls.size(); index++) {
            if (cancelled.getAsBoolean()) {
                return terminate(AgentResult.ExitReason.CANCELLED, "Task cancelled", round, state, session);
            }
            ToolCall call = calls.get(index);
            // A provider may reuse its call ID in different nodes, rounds or even in one batch.
            String invocation = nodeId + "/" + round + "/" + index;
            state.emit(new AgentEvent(AgentEvent.Type.TOOL_CALL, round, call.name(), call.arguments().toString(), true), invocation);
            ToolExecution preDispatchFailure = tools.preflight(call);
            if (session != null) preDispatchFailure = session.beforeTool(round, call, state.events, preDispatchFailure);
            ToolExecution execution = preDispatchFailure != null ? preDispatchFailure : tools.execute(call);
            state.emit(new AgentEvent(AgentEvent.Type.TOOL_RESULT, round, call.name(),
                    execution.toModelText(), execution.success()), invocation);
            state.history.add(ChatMessage.tool(call.id(), execution.toModelText()));
            if (execution.success()) {
                state.failureFingerprint = null;
                state.identicalFailures = 0;
            } else {
                String fingerprint = call.name() + "|" + call.arguments() + "|" + execution.errorCode();
                state.identicalFailures = fingerprint.equals(state.failureFingerprint) ? state.identicalFailures + 1 : 1;
                state.failureFingerprint = fingerprint;
            }
            if (session != null) session.afterTool(execution, state.history, state.events,
                    state.failureFingerprint, state.identicalFailures);
            if (state.identicalFailures >= 3) {
                return terminate(AgentResult.ExitReason.REPEATED_FAILURE,
                        "Stopped after three identical failed tool calls", round, state, session);
            }
        }
        return null;
    }

    private AgentResult finishResponse(LlmResponse response, int round, RunState state,
                                        DurableSession session) throws IOException {
        if (response.finishReason() == LlmResponse.FinishReason.LENGTH) {
            return terminate(AgentResult.ExitReason.LENGTH_LIMIT, response.content(), round, state, session);
        }
        if (response.content().isBlank()) {
            return terminate(AgentResult.ExitReason.EMPTY_RESPONSE, "Model returned no content or tools", round, state, session);
        }
        return terminate(AgentResult.ExitReason.COMPLETED, response.content(), round, state, session);
    }

    private AgentResult terminate(AgentResult.ExitReason reason, String answer, int rounds,
                                  RunState state, DurableSession session) throws IOException {
        state.emit(new AgentEvent(AgentEvent.Type.TERMINATED, rounds, reason.name(), answer,
                reason == AgentResult.ExitReason.COMPLETED));
        AgentResult result = new AgentResult(reason, answer, rounds, state.events, state.history);
        if (session != null) session.recordTerminal(result);
        return result;
    }
}
