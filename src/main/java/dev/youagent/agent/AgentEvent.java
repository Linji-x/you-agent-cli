package dev.youagent.agent;

/** Sequence is assigned on emission, never by sorting worker results after a run. */
public record AgentEvent(Type type, int round, String name, String detail, boolean success,
                         long sequence, String nodeId, String invocationId) {
    public AgentEvent(Type type, int round, String name, String detail, boolean success) {
        this(type, round, name, detail, success, 0, "", "");
    }

    public AgentEvent {
        nodeId = nodeId == null ? "" : nodeId;
        invocationId = invocationId == null ? "" : invocationId;
    }

    AgentEvent stamp(long number, String node, String invocation) {
        return new AgentEvent(type, round, name, detail, success, number, node, invocation);
    }

    public enum Type {
        MODEL_REQUEST,
        MODEL_RESPONSE,
        CONTEXT_COMPACTED,
        TOOL_CALL,
        TOOL_RESULT,
        TERMINATED
    }
}
