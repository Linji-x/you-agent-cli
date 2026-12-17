package dev.youagent.llm;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MeteredLlmClientTest {
    @Test
    void accountsForAllCallsWithoutPretendingMissingCountsAreZero() throws Exception {
        AtomicInteger index = new AtomicInteger();
        MeteredLlmClient client = new MeteredLlmClient((messages, tools) -> switch (index.incrementAndGet()) {
            case 1 -> new LlmResponse("plan", List.of(), LlmResponse.FinishReason.STOP,
                    new TokenUsage(20L, 3L, 23L));
            case 2 -> new LlmResponse("worker", List.of(), LlmResponse.FinishReason.STOP,
                    new TokenUsage(null, 5L, null));
            case 3 -> new LlmResponse("no usage", List.of(), LlmResponse.FinishReason.STOP);
            default -> throw new IOException("provider unavailable");
        });
        for (int i = 0; i < 3; i++) client.complete(List.of(), List.of());
        assertThrows(IOException.class, () -> client.complete(List.of(), List.of()));
        var report = client.snapshot();
        assertEquals(4, report.calls());
        assertEquals(2, report.callsWithUsage());
        assertEquals(2, report.callsWithoutUsage());
        assertEquals(1, report.failedCalls());
        assertEquals(20L, report.inputTokens());
        assertEquals(8L, report.outputTokens());
        assertEquals(23L, report.totalTokens());
        assertEquals(1, report.inputCountCalls());
        assertEquals(2, report.outputCountCalls());
        assertEquals(1, report.totalCountCalls());
    }

    @Test
    void noReportedUsageStaysNull() throws Exception {
        MeteredLlmClient client = new MeteredLlmClient((messages, tools) ->
                new LlmResponse("done", List.of(), LlmResponse.FinishReason.STOP));
        client.complete(List.of(), List.of());
        assertNull(client.snapshot().totalTokens());
        assertNull(client.snapshot().inputTokens());
        assertNull(client.snapshot().outputTokens());
    }

    @Test
    void invalidlyLargeConsumptionCannotTurnAValidResponseIntoClientFailure() throws Exception {
        MeteredLlmClient client = new MeteredLlmClient((messages, tools) ->
                new LlmResponse("done", List.of(), LlmResponse.FinishReason.STOP,
                        new TokenUsage(Long.MAX_VALUE, 1L, Long.MAX_VALUE)));
        client.complete(List.of(), List.of());
        assertEquals("done", client.complete(List.of(), List.of()).content());
        assertNull(client.snapshot().totalTokens());
        assertTrue(client.snapshot().usageOverflow());
        assertEquals(0, client.snapshot().failedCalls());
    }
}
