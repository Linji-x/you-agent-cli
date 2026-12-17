package dev.youagent.llm;

import java.io.IOException;
import java.math.BigInteger;
import java.util.List;
import java.util.Objects;

/** Counts every planner and worker call; absent usage is never represented as zero cost. */
public final class MeteredLlmClient implements LlmClient {
    public record UsageSummary(int calls, int callsWithUsage, int callsWithoutUsage, int failedCalls,
                               Long inputTokens, Long outputTokens, Long totalTokens,
                               int inputCountCalls, int outputCountCalls, int totalCountCalls,
                               boolean usageOverflow) { }

    private final LlmClient delegate;
    private int calls;
    private int callsWithUsage;
    private int failedCalls;
    private BigInteger inputTokens;
    private BigInteger outputTokens;
    private BigInteger totalTokens;
    private int inputCountCalls;
    private int outputCountCalls;
    private int totalCountCalls;

    public MeteredLlmClient(LlmClient delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    @Override
    public LlmResponse complete(List<ChatMessage> messages, List<ToolDefinition> tools) throws IOException {
        synchronized (this) { calls++; }
        try {
            LlmResponse response = delegate.complete(messages, tools);
            TokenUsage usage = response.usage();
            synchronized (this) {
                if (usage != null && usage.hasCounts()) {
                    callsWithUsage++;
                    inputTokens = add(inputTokens, usage.inputTokens());
                    outputTokens = add(outputTokens, usage.outputTokens());
                    totalTokens = add(totalTokens, usage.totalTokens());
                    if (usage.inputTokens() != null) inputCountCalls++;
                    if (usage.outputTokens() != null) outputCountCalls++;
                    if (usage.totalTokens() != null) totalCountCalls++;
                }
            }
            return response;
        } catch (IOException | RuntimeException failure) {
            synchronized (this) { failedCalls++; }
            throw failure;
        }
    }

    public synchronized UsageSummary snapshot() {
        return new UsageSummary(calls, callsWithUsage, calls - callsWithUsage, failedCalls,
                asLong(inputTokens), asLong(outputTokens), asLong(totalTokens), inputCountCalls,
                outputCountCalls, totalCountCalls, overflow(inputTokens) || overflow(outputTokens) || overflow(totalTokens));
    }

    private static BigInteger add(BigInteger accumulated, Long value) {
        return value == null ? accumulated : accumulated == null ? BigInteger.valueOf(value)
                : accumulated.add(BigInteger.valueOf(value));
    }

    private static Long asLong(BigInteger value) {
        return value == null || overflow(value) ? null : value.longValue();
    }

    private static boolean overflow(BigInteger value) {
        return value != null && value.bitLength() > 63;
    }
}
