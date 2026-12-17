package dev.youagent.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkspaceGuardTest {
    @Test
    void deniesDanglingFileAndDirectoryLinksBeforeTheyCanCreateOutsideFiles(@TempDir Path sandbox) throws Exception {
        Path workspace = Files.createDirectory(sandbox.resolve("workspace"));
        Path outside = sandbox.resolve("outside.txt");
        Path missingDirectory = sandbox.resolve("outside-dir");
        try {
            Files.createSymbolicLink(workspace.resolve("file-link"), outside);
            Files.createSymbolicLink(workspace.resolve("directory-link"), missingDirectory);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
            assumeTrue(false, "symbolic-link creation unavailable: " + unavailable.getClass().getSimpleName());
        }
        WorkspaceGuard guard = new WorkspaceGuard(workspace);
        assertThrows(SecurityException.class, () -> guard.resolve("file-link"));
        assertThrows(SecurityException.class, () -> guard.resolve("directory-link/created.txt"));
        assertFalse(Files.exists(outside));
        assertFalse(Files.exists(missingDirectory));
    }

    @Test
    void allowsNewNestedFilesAndRejectsLexicalEscape(@TempDir Path workspace) throws Exception {
        WorkspaceGuard guard = new WorkspaceGuard(workspace);
        assertEquals(workspace.resolve("new/nested.txt"), guard.resolve("new/nested.txt"));
        assertThrows(SecurityException.class, () -> guard.resolve("../outside.txt"));
    }
}
