package dev.youagent.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class McpConfigFingerprintTest {
    @Test
    void sameToolAliasCannotHideChangedTransportOrResolvedEnvironment(@TempDir Path workspace) throws Exception {
        Path file = workspace.resolve("mcp.json");
        Files.writeString(file, """
                {"servers":{"remote":{"transport":"streamable-http","url":"${ENDPOINT}",
                  "headers":{"Authorization":"Bearer ${TOKEN}"}}}}
                """);
        String first = loader("https://first.example/mcp", "private-test-value").fingerprint(file);
        String changedEndpoint = loader("https://second.example/mcp", "private-test-value").fingerprint(file);
        String changedIdentity = loader("https://first.example/mcp", "other-private-value").fingerprint(file);
        assertNotEquals(first, changedEndpoint);
        assertNotEquals(first, changedIdentity);
        assertTrue(first.matches("[0-9a-f]{64}"));
        assertFalse(first.contains("private-test-value"));
        assertEquals(first, loader("https://first.example/mcp", "private-test-value").fingerprint(file));
    }

    private McpConfigLoader loader(String endpoint, String token) {
        return new McpConfigLoader(new ObjectMapper(), Map.of("ENDPOINT", endpoint, "TOKEN", token));
    }
}
