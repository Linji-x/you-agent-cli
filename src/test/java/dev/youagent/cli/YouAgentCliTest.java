package dev.youagent.cli;

import dev.youagent.agent.ReActAgent;
import dev.youagent.llm.LlmResponse;
import dev.youagent.recovery.DurableSession;
import dev.youagent.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class YouAgentCliTest {
    @Test
    void terminalSessionCanBeReadWithoutProviderOrMcpInitialization(@TempDir Path workspace) throws Exception {
        String id;
        try (ToolRegistry tools = ToolRegistry.standard(workspace, Duration.ofSeconds(1));
             DurableSession session = DurableSession.create(workspace, "report findings", "test system", 2,
                     tools.definitions(), Map.of("mode", "offline"))) {
            id = session.id();
            var result = new ReActAgent((messages, definitions) -> new LlmResponse("Loop ended; not task acceptance.",
                    List.of(), LlmResponse.FinishReason.STOP), tools, 2, "test system").run(session.task(), session);
            assertTrue(result.loopCompleted());
        }
        // Runtime state is excluded from source manifests. This malformed config must not be loaded
        // just to show a recorded terminal result, and no provider was configured for the test.
        Files.writeString(workspace.resolve(".you-agent/mcp.json"), "malformed MCP config");
        assertEquals(0, YouAgentCli.run(new String[]{"--resume", id}, workspace));
        assertEquals(0, YouAgentCli.run(new String[]{"--session", id}, workspace));
    }

    @Test
    void frozenInputIsRejectedBeforeLoadingProviderConfiguration(@TempDir Path workspace) throws Exception {
        Path contract = workspace.resolve("contract.json");
        Files.writeString(contract, """
                {"schemaVersion":1,"objective":"do work","tasks":[
                {"id":"a","description":"a","dependsOn":["a"],
                "checks":[{"type":"file_text_equals","path":"result.txt","expected":"ok"}]}]}
                """);
        Files.writeString(workspace.resolve(".env"), "YOU_AGENT_BASE_URL=invalid URI with spaces\n");
        Exception failure = assertThrows(Exception.class, () -> YouAgentCli.run(new String[]{"--plan-contract", "contract.json"}, workspace));
        assertTrue(failure.getMessage().contains("invalid frozen contract"), failure.getMessage());
    }
}
