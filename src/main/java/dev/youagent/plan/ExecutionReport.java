package dev.youagent.plan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record ExecutionReport(Map<String, TaskStatus> statuses, Map<String, String> outputs) {
    public ExecutionReport {
        statuses = Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
        outputs = Collections.unmodifiableMap(new LinkedHashMap<>(outputs));
    }

    public boolean succeeded() {
        return !statuses.isEmpty()
                && statuses.values().stream().allMatch(status -> status == TaskStatus.SUCCEEDED);
    }

    /** Execution finished without failure; unchecked model stops remain explicitly unverified. */
    public boolean completed() {
        return !statuses.isEmpty() && statuses.values().stream().allMatch(status ->
                status == TaskStatus.SUCCEEDED || status == TaskStatus.COMPLETED_UNVERIFIED);
    }
}
