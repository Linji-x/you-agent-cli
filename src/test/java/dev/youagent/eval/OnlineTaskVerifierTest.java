package dev.youagent.eval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class OnlineTaskVerifierTest {
    private static final Path FIXTURES = Path.of("eval/online/fixtures");
    private static final String CORRECT = "public final class AuthService { public static boolean authenticateToken(String token) { return token != null && token.startsWith(\"usr-\") && token.length() > 4; } }";

    @Test void exactBytesRejectSubstringAndExtraText(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E02", workspace);
        Files.writeString(workspace.resolve("message.txt"), "NOT status=ready\n");
        assertFalse(prepared.verify().passed());
        Files.writeString(workspace.resolve("message.txt"), "status=ready\nextra");
        assertFalse(prepared.verify().passed());
        Files.writeString(workspace.resolve("message.txt"), "status=ready\n");
        assertTrue(prepared.verify().passed());
    }
    @Test void codeLocationAndPlanArtifactsRequireExactBytes(@TempDir Path workspace) throws Exception {
        var locate = new OnlineTaskVerifier(FIXTURES).prepare("E01", workspace.resolve("locate"));
        Files.writeString(workspace.resolve("locate/eval-locate.txt"), "AuthService#authenticateToken unrelated\n");
        assertFalse(locate.verify().passed());
        Files.writeString(workspace.resolve("locate/eval-locate.txt"), "AuthService#authenticateToken\n");
        assertTrue(locate.verify().passed());
        var plan = new OnlineTaskVerifier(FIXTURES).prepare("E05", workspace.resolve("plan"));
        Files.writeString(workspace.resolve("plan/plan-result.txt"), "unplanned");
        assertFalse(plan.verify().passed());
    }
    @Test void correctRepairCompilesAndPassesFrozenJavaChecks(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E06", workspace);
        Files.writeString(workspace.resolve("src/AuthService.java"), CORRECT);
        var evidence = prepared.verify();
        assertTrue(evidence.passed(), evidence.detail());
        assertEquals(0, evidence.compile().exitCode()); assertEquals(0, evidence.execution().exitCode());
        assertEquals("java_acceptance_verified", evidence.reason());
        assertFalse(evidence.frozenTestsSha256().isBlank());
    }
    @Test void originalAndWrongPatchCannotPass(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E06", workspace);
        assertEquals("acceptance_failed", prepared.verify().reason());
        Files.writeString(workspace.resolve("src/AuthService.java"), "public class AuthService { public static boolean authenticateToken(String token) { return token != null && !token.isEmpty(); } }");
        assertFalse(prepared.verify().passed());
    }
    @Test void exitZeroWithoutFrozenHarnessCompletionIsRejected(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E06", workspace);
        Files.writeString(workspace.resolve("src/AuthService.java"), "public class AuthService { public static boolean authenticateToken(String token) { System.exit(0); return true; } }");
        var result = prepared.verify();
        assertEquals(0, result.execution().exitCode()); assertFalse(result.passed());
    }
    @Test void forgedTestsAndUnexpectedDirectoriesAreRejectedBeforeCompile(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E06", workspace);
        Files.writeString(workspace.resolve("AuthAcceptance.java"), "// pretend acceptance passed");
        var result = prepared.verify(); assertEquals("source_boundary_violation", result.reason()); assertNull(result.compile());
        Files.delete(workspace.resolve("AuthAcceptance.java")); Files.createDirectory(workspace.resolve("hidden"));
        assertEquals("source_boundary_violation", prepared.verify().reason());
    }
    @Test void changedOrDeletedCompanionIsRejected(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E06", workspace);
        Files.writeString(workspace.resolve("src/TokenClient.java"), "// changed");
        assertEquals("source_boundary_violation", prepared.verify().reason());
        Files.delete(workspace.resolve("src/TokenClient.java"));
        assertEquals("source_boundary_violation", prepared.verify().reason());
    }
    @Test void markerArtifactCannotHideUnrepairedJava(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E04", workspace);
        Files.writeString(workspace.resolve("recovery.ok"), "recovered");
        assertEquals("compiler_failed", prepared.verify().reason());
        Files.writeString(workspace.resolve("Broken.java"), "public class Broken { public static void main(String[] args) throws Exception { java.nio.file.Files.writeString(java.nio.file.Path.of(\"recovery.ok\"), \"recovered\"); } }");
        assertTrue(prepared.verify().passed());
    }
    @Test void commandSourceIsFrozenAndIndependentlyExecuted(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E03", workspace);
        Files.writeString(workspace.resolve("command.ok"), "command verified");
        assertTrue(prepared.verify().passed());
        Files.writeString(workspace.resolve("CommandFixture.java"), "// source replaced");
        var result = prepared.verify(); assertFalse(result.passed()); assertNull(result.compile());
    }
    @Test void actualCompilerTimeoutCannotBecomeAcceptance(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES, Duration.ofMillis(1), Duration.ofSeconds(2)).prepare("E06", workspace);
        Files.writeString(workspace.resolve("src/AuthService.java"), CORRECT);
        var result = prepared.verify(); assertEquals("compiler_timeout", result.reason());
        assertTrue(result.compile().timedOut()); assertNull(result.compile().exitCode());
    }
    @Test void actualHangingJavaHitsRuntimeTimeout(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES, Duration.ofSeconds(15), Duration.ofMillis(300)).prepare("E06", workspace);
        Files.writeString(workspace.resolve("src/AuthService.java"), "public class AuthService { public static boolean authenticateToken(String token) { while (true) {} } }");
        var result = prepared.verify(); assertEquals("execution_timeout", result.reason());
        assertTrue(result.execution().timedOut()); assertNull(result.execution().exitCode());
    }
    @Test void danglingCandidateSymlinkIsRejected(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E06", workspace);
        Files.delete(workspace.resolve("src/AuthService.java"));
        try { Files.createSymbolicLink(workspace.resolve("src/AuthService.java"), workspace.resolve("does-not-exist")); }
        catch (Exception unsupported) { assumeTrue(false, "symlink privilege unavailable"); }
        assertEquals("source_boundary_violation", prepared.verify().reason());
    }
    @Test void runtimeDirectoryDoesNotPermitArbitraryCandidateFiles(@TempDir Path workspace) throws Exception {
        var prepared = new OnlineTaskVerifier(FIXTURES).prepare("E02", workspace);
        Files.createDirectory(workspace.resolve(".you-agent"));
        Files.writeString(workspace.resolve(".you-agent/extra.java"), "// outside declared scope");
        Files.writeString(workspace.resolve("message.txt"), "status=ready\n");
        assertEquals("source_boundary_violation", prepared.verify().reason());
    }
    @Test void frozenExternalTestChangeIsRejected(@TempDir Path workspace) throws Exception {
        Path copied = workspace.resolve("fixtures");
        try (var files = Files.walk(FIXTURES)) {
            for (Path path : files.toList()) {
                Path destination = copied.resolve(FIXTURES.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(destination); else Files.copy(path, destination);
            }
        }
        var prepared = new OnlineTaskVerifier(copied).prepare("E06", workspace.resolve("candidate"));
        Files.writeString(copied.resolve("auth/AuthAcceptance.java"), "// modified after contract capture");
        assertEquals("frozen_test_changed", prepared.verify().reason());
    }
    @Test void copiedSourceMustMatchTheManifestEvenIfOriginalLooksUnchanged(@TempDir Path workspace) throws Exception {
        var verifier = new OnlineTaskVerifier(FIXTURES, Duration.ofSeconds(15), Duration.ofSeconds(5),
                path -> path.getFileName().toString().equals("AuthService.java") ? CORRECT.getBytes(java.nio.charset.StandardCharsets.UTF_8) : Files.readAllBytes(path));
        var prepared = verifier.prepare("E06", workspace);
        // Model a transient correct read followed by restoration of the original failing candidate.
        var result = prepared.verify();
        assertEquals("source_changed_during_verification", result.reason()); assertNull(result.compile());
        assertTrue(Files.readString(workspace.resolve("src/AuthService.java")).contains("startsWith"));
    }
}
