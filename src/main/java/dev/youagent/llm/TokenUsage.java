package dev.youagent.llm;

/** Provider-reported token counts. Null fields mean the provider did not report that count. */
public record TokenUsage(Long inputTokens, Long outputTokens, Long totalTokens) {
    public TokenUsage {
        if (negative(inputTokens) || negative(outputTokens) || negative(totalTokens)) {
            throw new IllegalArgumentException("token counts must be nonnegative");
        }
    }

    public boolean hasCounts() {
        return inputTokens != null || outputTokens != null || totalTokens != null;
    }

    private static boolean negative(Long value) {
        return value != null && value < 0;
    }
}
