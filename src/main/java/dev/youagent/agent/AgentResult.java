package dev.youagent.agent;

import dev.youagent.llm.ChatMessage;

import java.util.List;

public record AgentResult(
        ExitReason exitReason,
        String answer,
        int rounds,
        List<AgentEvent> events,
        List<ChatMessage> history
) {
    public AgentResult {
        answer = answer == null ? "" : answer;
        events = List.copyOf(events);
        history = List.copyOf(history);
    }

    /** A normal model-loop stop, not evidence that the requested task succeeded. */
    public boolean loopCompleted() {
        return exitReason == ExitReason.COMPLETED;
    }

    /**
     * @deprecated Use {@link #loopCompleted()}; task acceptance requires a separate verifier.
     */
    @Deprecated
    public boolean completed() {
        return loopCompleted();
    }

    public enum ExitReason {
        COMPLETED,
        TOOL_CONDITION,
        MAX_ROUNDS,
        REPEATED_FAILURE,
        EMPTY_RESPONSE,
        LENGTH_LIMIT,
        CLIENT_ERROR,
        CANCELLED
    }
}
