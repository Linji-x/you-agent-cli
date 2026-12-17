package dev.youagent.eval;

import dev.youagent.llm.MeteredLlmClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public record OnlineEvaluationReport(Instant generatedAt, String gitCommit, boolean gitDirty, String datasetSha256,
        Map<String, String> fixtureManifest, String javaVersion,
        String operatingSystem, String model, String evaluationMode, int repetitions,
        int maxModelCallsPerAttempt, int total, int passed, double completionRate, List<CaseResult> results,
        List<StrategySummary> strategySummaries, List<PairedResult> pairedResults) {
    public OnlineEvaluationReport {
        fixtureManifest = Map.copyOf(fixtureManifest); results = List.copyOf(results);
        strategySummaries = List.copyOf(strategySummaries); pairedResults = List.copyOf(pairedResults);
    }
    public record StrategySummary(String strategy, int accepted, int total) { }
    public record PairedResult(String taskId, int repetition, boolean baselineAccepted, boolean dagAccepted, String outcome) { }

    public record CaseResult(String id, String category, String strategy, int repetition, boolean passed,
            boolean loopCompleted, boolean procedureVerified, int rounds, int toolCalls, long durationMs, int contextEstimateTokens,
            MeteredLlmClient.UsageSummary usage, String verification, OnlineTaskVerifier.Verification evidence,
            String error) {
        /** Final retained context size only, not cumulative API consumption or cost. */
        @Deprecated public int estimatedTokens() { return contextEstimateTokens; }
    }
}
