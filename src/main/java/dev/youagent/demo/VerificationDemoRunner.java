package dev.youagent.demo;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.llm.LlmClient;
import dev.youagent.llm.LlmResponse;
import dev.youagent.llm.ToolCall;
import dev.youagent.plan.PlanExecuteAgent;
import dev.youagent.plan.PlanRunResult;
import dev.youagent.tool.ToolRegistry;
import dev.youagent.verification.FrozenPlanContract;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline clients exercise the production plan/worker/verifier path; this is not model quality data. */
public final class VerificationDemoRunner {
    private static final String CONTRACT = """
            {"schemaVersion":1,"objective":"Write greeting.txt exactly hello plus newline",
             "tasks":[{"id":"write","description":"Write greeting.txt exactly hello plus newline",
              "dependsOn":[],"checks":[{"type":"file_text_equals","path":"greeting.txt","expected":"hello\\n"}]}]}
            """;

    public String run() throws Exception {
        Path sandbox = Files.createTempDirectory("you-agent-verification-");
        try {
            Path source = sandbox.resolve("contract.json");
            Files.writeString(source, CONTRACT);
            FrozenPlanContract contract = FrozenPlanContract.load(source, sandbox);
            try (ToolRegistry tools = ToolRegistry.standard(sandbox, Duration.ofSeconds(2))) {
                LlmClient falseClaim = (messages, definitions) -> new LlmResponse("Done, all tests passed.",
                        List.of(), LlmResponse.FinishReason.STOP);
                PlanRunResult rejected = new PlanExecuteAgent(falseClaim, tools, 3, 1)
                        .runFrozen(contract.objective(), contract);
                if (rejected.report().succeeded()) throw new IOException("false completion claim was accepted");
                AtomicInteger calls = new AtomicInteger();
                LlmClient writesArtifact = (messages, definitions) -> calls.incrementAndGet() == 1
                        ? new LlmResponse("", List.of(new ToolCall("write-1", "write_file",
                            new ObjectMapper().createObjectNode().put("path", "greeting.txt").put("content", "hello\n"))),
                            LlmResponse.FinishReason.TOOL_CALLS)
                        : new LlmResponse("Created greeting.txt.", List.of(), LlmResponse.FinishReason.STOP);
                PlanRunResult accepted = new PlanExecuteAgent(writesArtifact, tools, 3, 1)
                        .runFrozen(contract.objective(), contract);
                if (!accepted.report().succeeded()) throw new IOException("exact artifact was rejected: " + accepted.report());
                return "Offline frozen-plan replay (deterministic clients, production executor)\n"
                        + "false completion claim -> NOT_ACCEPTED\n"
                        + "real tool write + fresh exact UTF-8 check -> ACCEPTED\n"
                        + accepted.report().outputs().get("write") + "\n";
            }
        } finally {
            try (var paths = Files.walk(sandbox)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
