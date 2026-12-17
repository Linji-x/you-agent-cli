package dev.youagent.repair;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.process.ChildEnvironment;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** One model process with serialized JSON lines. No sockets, request-provided paths or shell. */
public final class LocalModel implements RepairRunner.Model, AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ExecutorService readerThread = Executors.newSingleThreadExecutor(job -> {
        Thread thread = new Thread(job, "local-model-replies");
        thread.setDaemon(true);
        return thread;
    });
    private final Process process;
    private final BufferedReader input;
    private final BufferedWriter output;
    private final JsonNode info;

    public LocalModel(Path worker, Path model) throws IOException {
        if (!Files.isRegularFile(worker) || !Files.isRegularFile(model))
            throw new IOException("Supply an existing GGUF model and run from the repository root.");
        String python = System.getenv().getOrDefault("YOU_AGENT_PYTHON", "python");
        String layers = Integer.toString(Integer.parseInt(System.getenv().getOrDefault("YOU_AGENT_GPU_LAYERS", "-1")));
        String decoding = System.getenv().getOrDefault("YOU_AGENT_DECODING", "grammar");
        var builder = new ProcessBuilder(python, "-u", "-X", "utf8", worker.toAbsolutePath().toString(),
                "--model", model.toAbsolutePath().toString(), "--gpu-layers", layers, "--decoding", decoding);
        ChildEnvironment.restrict(builder.environment());
        String devices = System.getenv("GGML_VK_VISIBLE_DEVICES");
        if (devices != null && devices.matches("[0-9]+(,[0-9]+)*"))
            builder.environment().put("GGML_VK_VISIBLE_DEVICES", devices);
        String packages = System.getenv("YOU_AGENT_PYTHON_PACKAGES");
        if (packages != null) builder.environment().put("PYTHONPATH", packages);
        process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        input = process.inputReader(StandardCharsets.UTF_8);
        output = process.outputWriter(StandardCharsets.UTF_8);
        try {
            info = read();
            if (!info.path("ready").asBoolean() || !info.path("sha256").asText().matches("[a-f0-9]{64}"))
                throw new IOException("Local model failed to initialize.");
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    public JsonNode metadata() { return info.deepCopy(); }

    @Override public synchronized RepairRunner.Proposal generate(RepairRunner.Request request) throws IOException {
        if (!process.isAlive()) throw new IOException("Local model process unavailable.");
        output.write(JSON.writeValueAsString(request));
        output.newLine();
        output.flush();
        JsonNode reply = read();
        if (reply.has("error") || !reply.path("expression").isTextual()) throw new IOException("Local inference failed.");
        return JSON.treeToValue(reply, RepairRunner.Proposal.class);
    }

    private JsonNode read() throws IOException {
        try {
            String line = readerThread.submit(input::readLine).get(180, TimeUnit.SECONDS);
            if (line == null || line.length() > 16384) throw new IOException("Invalid reply from local model.");
            return JSON.readTree(line);
        } catch (InterruptedException interrupted) {
            close();
            Thread.currentThread().interrupt();
            throw new IOException("Model request interrupted.", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            close();
            throw new IOException("Local model read failed.", failure);
        }
    }

    @Override public void close() {
        process.destroyForcibly();
        readerThread.shutdownNow();
        try {
            process.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
