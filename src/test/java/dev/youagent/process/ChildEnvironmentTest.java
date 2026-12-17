package dev.youagent.process;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ChildEnvironmentTest {
    @Test void keepPlatformVariablesAcrossWindowsAndLinuxWithoutCopyingProviderKeys() {
        var input = new HashMap<>(Map.of("Path", "bin", "SYSTEMROOT", "os", "LANG", "en",
                "YOU_AGENT_API_KEY", "synthetic", "AWS_SESSION_TOKEN", "synthetic", "JAVA_TOOL_OPTIONS", "x"));
        ChildEnvironment.restrict(input);
        assertEquals(Map.of("Path", "bin", "SYSTEMROOT", "os", "LANG", "en"), input);
    }
}
