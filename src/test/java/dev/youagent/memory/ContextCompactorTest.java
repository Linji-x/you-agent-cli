package dev.youagent.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.llm.ChatMessage;
import dev.youagent.llm.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContextCompactorTest {
    @Test
    void compactsASingleLongTaskWithoutLosingObjectiveOrSplittingToolBatches() {
        ObjectMapper mapper = new ObjectMapper();
        List<ChatMessage> history = new ArrayList<>(List.of(ChatMessage.system("system"),
                ChatMessage.user("Fix the original boundary bug and preserve its tests.")));
        for (int round = 1; round <= 5; round++) {
            ToolCall first = new ToolCall("r" + round + "a", "read_file", mapper.createObjectNode().put("path", "A.java"));
            ToolCall second = new ToolCall("r" + round + "b", "read_file", mapper.createObjectNode().put("path", "B.java"));
            history.add(ChatMessage.assistant("inspect", List.of(first, second)));
            history.add(ChatMessage.tool(first.id(), "a".repeat(4_000)));
            history.add(ChatMessage.tool(second.id(), "b".repeat(4_000)));
        }
        ContextCompactor compactor = new ContextCompactor(1_000, 80, 2, 8_000,
                ContextCompactor::deterministicSummary);
        var result = compactor.compactIfNeeded(history);
        assertTrue(result.compressed());
        assertTrue(result.tokensAfter() < result.tokensBefore());
        assertEquals(history.get(1), result.messages().get(1));
        assertTrue(result.messages().containsAll(history.subList(history.size() - 6, history.size())));
        assertEquals(4, result.messages().stream().filter(message -> message.role().equals("tool")).count());
        assertEquals("assistant", result.messages().get(2).role(), "untrusted summary must not become system instructions");
        assertEquals(2, result.messages().stream().filter(message -> !message.toolCalls().isEmpty()).count());
        assertEquals(17, history.size(), "compaction must not mutate the audit input");
    }

    @Test
    void doesNotSummarizeUnansweredToolCalls() {
        ObjectMapper mapper = new ObjectMapper();
        List<ChatMessage> history = new ArrayList<>(List.of(ChatMessage.system("system"), ChatMessage.user("goal")));
        for (int i = 1; i <= 3; i++) {
            ToolCall call = new ToolCall("r" + i, "read_file", mapper.createObjectNode().put("path", "A.java"));
            history.add(ChatMessage.assistant("x".repeat(100), List.of(call)));
            if (i < 3) history.add(ChatMessage.tool(call.id(), "done"));
        }
        assertFalse(new ContextCompactor(10, 80, 2, 8_000, ContextCompactor::deterministicSummary)
                .compactIfNeeded(history).compressed());
    }
}
