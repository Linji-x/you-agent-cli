package dev.youagent.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** One emission order per run. Observers must be quick and must never run model or tool code. */
public final class EventTrace {
    private final List<AgentEvent> events = new ArrayList<>();
    private final Consumer<AgentEvent> observer;

    public EventTrace() { this(event -> {}); }

    public EventTrace(Consumer<AgentEvent> observer) { this.observer = observer; }

    synchronized AgentEvent record(AgentEvent event, String node, String invocation) {
        AgentEvent stamped = event.stamp(events.size() + 1L, node, invocation);
        events.add(stamped);
        observer.accept(stamped);
        return stamped;
    }

    public synchronized List<AgentEvent> snapshot() { return List.copyOf(events); }
}
