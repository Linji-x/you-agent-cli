package dev.youagent.plan;

/** A caller-owned deterministic result, an unchecked model stop, or a failure. */
public record TaskOutcome(TaskStatus status, String output) {
    public TaskOutcome {
        if (status != TaskStatus.SUCCEEDED && status != TaskStatus.COMPLETED_UNVERIFIED
                && status != TaskStatus.FAILED && status != TaskStatus.BLOCKED) {
            throw new IllegalArgumentException("task outcome must be terminal");
        }
        output = output == null ? "" : output;
    }

    /** Compatibility for trusted deterministic task handlers, not model completion claims. */
    public TaskOutcome(boolean success, String output) {
        this(success ? TaskStatus.SUCCEEDED : TaskStatus.FAILED, output);
    }

    public boolean success() {
        return status == TaskStatus.SUCCEEDED;
    }

    /** The caller has checked this deterministic operation or independently verified its artifacts. */
    public static TaskOutcome success(String output) {
        return new TaskOutcome(TaskStatus.SUCCEEDED, output);
    }

    public static TaskOutcome completedUnverified(String output) {
        return new TaskOutcome(TaskStatus.COMPLETED_UNVERIFIED, output);
    }

    public static TaskOutcome failure(String output) {
        return new TaskOutcome(TaskStatus.FAILED, output);
    }

    public static TaskOutcome blocked(String output) {
        return new TaskOutcome(TaskStatus.BLOCKED, output);
    }
}
