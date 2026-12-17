package dev.youagent.eval;

/** planMode is retained for older task data; evaluation runs every task in both strategy arms. */
public record OnlineEvalTask(String id, String category, String prompt, boolean planMode) {
}
