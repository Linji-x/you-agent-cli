package dev.youagent.eval;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Independent checks for a small trusted-fixture evaluation, not a hostile-code sandbox. */
public final class OnlineTaskVerifier {
    private static final Set<String> RUNTIME_FILES = Set.of(".you-agent", ".you-agent/code-index.db",
            ".you-agent/code-index.db-wal", ".you-agent/code-index.db-shm");
    private final Path fixtures;
    private final Duration compileTimeout;
    private final Duration runTimeout;
    private final SourceReader sourceReader;

    public OnlineTaskVerifier(Path fixtures) {
        this(fixtures, Duration.ofSeconds(15), Duration.ofSeconds(5));
    }

    OnlineTaskVerifier(Path fixtures, Duration compileTimeout, Duration runTimeout) {
        this(fixtures, compileTimeout, runTimeout, Files::readAllBytes);
    }

    OnlineTaskVerifier(Path fixtures, Duration compileTimeout, Duration runTimeout, SourceReader sourceReader) {
        this.fixtures = fixtures.toAbsolutePath().normalize();
        this.compileTimeout = compileTimeout;
        this.runTimeout = runTimeout;
        this.sourceReader = sourceReader;
    }

    public Prepared prepare(String id, Path workspace) throws IOException {
        Map<String, byte[]> inputs = new LinkedHashMap<>();
        Set<String> allowed;
        List<String> sources = List.of();
        String harness = "";
        switch (id) {
            case "E01" -> { inputs.put("src/AuthService.java", read("auth/src/AuthService.java")); allowed = Set.of("eval-locate.txt"); }
            case "E02" -> { inputs.put("message.txt", bytes("status=old\n")); allowed = Set.of("message.txt"); }
            case "E03" -> { inputs.put("CommandFixture.java", read("command/CommandFixture.java")); allowed = Set.of("command.ok");
                sources = List.of("CommandFixture.java"); harness = "command/CommandAcceptance.java"; }
            case "E04" -> { inputs.put("Broken.java", read("recovery/Broken.java")); allowed = Set.of("Broken.java", "recovery.ok");
                sources = List.of("Broken.java"); harness = "recovery/RecoveryAcceptance.java"; }
            case "E05" -> { inputs.put("README.txt", bytes("plan evaluation workspace\n")); allowed = Set.of("plan-result.txt"); }
            case "E06" -> { inputs.put("src/AuthService.java", read("auth/src/AuthService.java"));
                inputs.put("src/TokenClient.java", read("auth/src/TokenClient.java")); allowed = Set.of("src/AuthService.java");
                sources = List.of("src/AuthService.java", "src/TokenClient.java"); harness = "auth/AuthAcceptance.java"; }
            default -> throw new IOException("unknown evaluation task: " + id);
        }
        for (var input : inputs.entrySet()) {
            Path destination = workspace.resolve(input.getKey());
            Files.createDirectories(destination.getParent());
            Files.write(destination, input.getValue());
        }
        byte[] frozenTests = harness.isEmpty() ? new byte[0] : read(harness);
        return new Prepared(id, workspace, manifest(workspace), allowed, sources, harness, frozenTests);
    }

    private byte[] read(String relative) throws IOException {
        Path file = fixtures.resolve(relative);
        if (Files.isSymbolicLink(file) || !file.toRealPath().startsWith(fixtures.toRealPath())) {
            throw new IOException("fixture link escapes its trusted root");
        }
        return Files.readAllBytes(file);
    }

    public final class Prepared {
        private final String id;
        private final Path workspace;
        private final Map<String, String> baseline;
        private final Set<String> allowed;
        private final List<String> sources;
        private final String harness;
        private final byte[] frozenTests;

        private Prepared(String id, Path workspace, Map<String, String> baseline, Set<String> allowed,
                List<String> sources, String harness, byte[] frozenTests) {
            this.id = id; this.workspace = workspace; this.baseline = Map.copyOf(baseline); this.allowed = allowed;
            this.sources = sources; this.harness = harness; this.frozenTests = frozenTests.clone();
        }

        public Verification verify() throws IOException {
            Map<String, String> before;
            try { before = manifest(workspace); checkBoundary(before); }
            catch (IOException failure) { return failure("source_boundary_violation", failure.getMessage(), Map.of(), null, null); }
            if (!harness.isEmpty() && !java.util.Arrays.equals(read(harness), frozenTests)) {
                return failure("frozen_test_changed", "trusted acceptance input changed", before, null, null);
            }
            if (sources.isEmpty()) {
                String file = switch (id) { case "E01" -> "eval-locate.txt"; case "E02" -> "message.txt"; default -> "plan-result.txt"; };
                String expected = switch (id) { case "E01" -> "AuthService#authenticateToken\n"; case "E02" -> "status=ready\n"; default -> "planned"; };
                boolean exact = digest(bytes(expected)).equals(before.get(file)) && before.equals(manifest(workspace));
                return new Verification(exact, exact ? "artifact_verified" : "artifact_mismatch",
                        file + " exact bytes=" + exact, before, digest(frozenTests), null, null);
            }
            if (id.equals("E03") && !digest(bytes("command verified")).equals(before.get("command.ok"))) {
                return failure("artifact_mismatch", "command.ok must have exact bytes", before, null, null);
            }
            if (id.equals("E04") && !digest(bytes("recovered")).equals(before.get("recovery.ok"))) {
                return failure("artifact_mismatch", "recovery.ok must have exact bytes", before, null, null);
            }
            Path build = Files.createTempDirectory("you-agent-independent-verifier-");
            ProcessEvidence compile = null;
            ProcessEvidence execution = null;
            try {
                Path classes = Files.createDirectory(build.resolve("classes"));
                List<String> command = new ArrayList<>(List.of(javaBinary("javac"), "--release", "17", "-encoding", "UTF-8", "-d", classes.toString()));
                for (String source : sources) {
                    Path copy = build.resolve(source);
                    byte[] sourceBytes = sourceReader.read(workspace.resolve(source));
                    if (!digest(sourceBytes).equals(before.get(source))) {
                        return failure("source_changed_during_verification", "copied source differs from recorded manifest", before, null, null);
                    }
                    Files.createDirectories(copy.getParent()); Files.write(copy, sourceBytes);
                    command.add(copy.toString());
                }
                String main = Path.of(harness).getFileName().toString().replace(".java", "");
                Path tests = build.resolve(main + ".java"); Files.write(tests, frozenTests); command.add(tests.toString());
                compile = process(command, build, compileTimeout, "javac --release 17 <frozen sources and tests>");
                if (compile.timedOut() || compile.exitCode() == null || compile.exitCode() != 0) {
                    return failure(compile.timedOut() ? "compiler_timeout" : "compiler_failed", "independent compilation failed", before, compile, null);
                }
                String challenge = UUID.randomUUID().toString().replace("-", "");
                execution = process(List.of(javaBinary("java"), "-Dfile.encoding=UTF-8", "-cp", classes.toString(), main, challenge),
                        build, runTimeout, "java <frozen acceptance class> <fresh challenge>");
                boolean unchanged = before.equals(manifest(workspace));
                boolean testsUnchanged = java.util.Arrays.equals(read(harness), frozenTests);
                boolean passed = unchanged && testsUnchanged && !execution.timedOut() && execution.exitCode() != null
                        && execution.exitCode() == 0 && execution.output().equals("COMPLETE " + challenge + "\n");
                String reason = !unchanged || !testsUnchanged ? "artifacts_changed_during_verification"
                        : execution.timedOut() ? "execution_timeout" : passed ? "java_acceptance_verified" : "acceptance_failed";
                return new Verification(passed, reason, "independent Java acceptance=" + passed, before,
                        digest(frozenTests), compile, execution);
            } finally { deleteTree(build); }
        }

        private void checkBoundary(Map<String, String> actual) throws IOException {
            for (var entry : baseline.entrySet()) {
                if (!actual.containsKey(entry.getKey())) throw new IOException("required input missing: " + entry.getKey());
                if (!allowed.contains(entry.getKey()) && !entry.getValue().equals(actual.get(entry.getKey())))
                    throw new IOException("frozen input changed: " + entry.getKey());
            }
            for (String path : actual.keySet()) {
                if (!baseline.containsKey(path) && !allowed.contains(path)) throw new IOException("unexpected candidate entry: " + path);
            }
        }

        private Verification failure(String reason, String detail, Map<String, String> hashes,
                ProcessEvidence compile, ProcessEvidence execution) {
            return new Verification(false, reason, detail, hashes, digest(frozenTests), compile, execution);
        }
    }

    static Map<String, String> manifest(Path root) throws IOException {
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("invalid candidate root");
        Path realRoot = root.toRealPath();
        Map<String, String> result = new LinkedHashMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            private String checked(Path path, BasicFileAttributes attrs) throws IOException {
                String relative = root.relativize(path).toString().replace('\\', '/');
                if (attrs.isSymbolicLink() || !path.toRealPath().startsWith(realRoot)) throw new IOException("candidate link forbidden: " + relative);
                return relative;
            }
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String path = checked(dir, attrs); if (!path.isEmpty() && !path.equals(".you-agent")) result.put(path, "directory");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String path = checked(file, attrs); if (!attrs.isRegularFile()) throw new IOException("non-regular candidate entry");
                if (path.equals(".you-agent") || !RUNTIME_FILES.contains(path)) result.put(path, digest(Files.readAllBytes(file)));
                return FileVisitResult.CONTINUE;
            }
        });
        return Map.copyOf(result);
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String javaBinary(String name) { return Path.of(System.getProperty("java.home"), "bin", name + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : "")).toString(); }
    private static ProcessEvidence process(List<String> command, Path cwd, Duration timeout, String label) throws IOException {
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        // A killed Windows launcher may still own the redirected log at cleanup.
        // Drain the pipe even after the capture cap to avoid backpressure on javac.
        var capture = new java.io.ByteArrayOutputStream();
        var captureFailure = new java.util.concurrent.atomic.AtomicReference<IOException>();
        Thread reader = new Thread(() -> {
            try (var pipe = process.getInputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = pipe.read(buffer)) != -1; ) {
                    capture.write(buffer, 0, Math.min(n, 64_000 - capture.size()));
                }
            } catch (IOException closedAfterKill) {
                captureFailure.set(closedAfterKill);
            }
        }, "verifier-output");
        reader.setDaemon(true);
        reader.start();
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                List<ProcessHandle> descendants = process.descendants().toList();
                descendants.forEach(ProcessHandle::destroyForcibly); process.destroyForcibly(); process.waitFor(2, TimeUnit.SECONDS);
            }
            reader.join(2_000);
            if (finished && reader.isAlive()) throw new IOException("verifier output incomplete");
            if (finished && captureFailure.get() != null) throw new IOException("cannot read verifier output", captureFailure.get());
        } catch (InterruptedException interrupted) { process.descendants().forEach(ProcessHandle::destroyForcibly); process.destroyForcibly(); Thread.currentThread().interrupt(); throw new IOException("verifier interrupted", interrupted); }
        return new ProcessEvidence(label, finished ? process.exitValue() : null, !finished,
                capture.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }
    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Path absolute = root.toRealPath();
        Path expected = root.toAbsolutePath().normalize().getParent().toRealPath().resolve(root.getFileName());
        if (Files.isSymbolicLink(root) || !absolute.equals(expected)) { Files.delete(root); return; }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(dir) || !dir.toRealPath().startsWith(absolute)) {
                    Files.delete(dir); return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure; Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }
    public record ProcessEvidence(String command, Integer exitCode, boolean timedOut, String output) { }
    @FunctionalInterface interface SourceReader { byte[] read(Path path) throws IOException; }
    public record Verification(boolean passed, String reason, String detail, Map<String, String> candidateManifest,
            String frozenTestsSha256, ProcessEvidence compile, ProcessEvidence execution) {
        public Verification { candidateManifest = Map.copyOf(candidateManifest); }
    }
}
