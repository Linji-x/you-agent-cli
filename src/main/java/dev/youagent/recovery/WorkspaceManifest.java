package dev.youagent.recovery;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** A source-tree fingerprint, not an operating-system sandbox. */
public final class WorkspaceManifest {
    public static final Set<String> EXCLUDED_ROOT_DIRECTORIES = Set.of(".git", ".tools", ".you-agent", "target");
    public record Entry(String type, String sha256) { }

    private WorkspaceManifest() { }

    public static Map<String, Entry> capture(Path workspace) throws IOException {
        Path root = workspace.toRealPath();
        Map<String, Entry> entries = new TreeMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (!directory.equals(root)) {
                    Path relative = root.relativize(directory);
                    if (relative.getNameCount() == 1 && EXCLUDED_ROOT_DIRECTORIES.contains(relative.toString())) {
                        // Excluded state/build roots must still not redirect outside the workspace.
                        ordinary(directory);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    ordinary(directory);
                    entries.put(key(relative), new Entry("directory", ""));
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                ordinary(file);
                if (!attributes.isRegularFile()) {
                    throw new IOException("Non-regular workspace entry: " + root.relativize(file));
                }
                entries.put(key(root.relativize(file)), new Entry("file", hashFile(file)));
                return FileVisitResult.CONTINUE;
            }
        });
        return entries;
    }

    public static Path writeTarget(Path workspace, String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IOException("write_file requires a path");
        Path root = workspace.toRealPath();
        Path given = Path.of(raw);
        Path target = given.isAbsolute() ? given.normalize() : root.resolve(given).normalize();
        if (!target.startsWith(root) || target.equals(root)) throw new IOException("Write path escapes the workspace");
        Path relative = root.relativize(target);
        if (EXCLUDED_ROOT_DIRECTORIES.contains(relative.getName(0).toString())) {
            throw new IOException("A durable task cannot write into an excluded runtime/build directory");
        }
        Path cursor = target;
        while (!cursor.equals(root)) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) ordinary(cursor);
            cursor = cursor.getParent();
        }
        return target;
    }

    static Map<String, Entry> afterWrite(Path workspace, Map<String, Entry> before, Path target, String content) throws IOException {
        Path relative = workspace.toRealPath().relativize(target);
        Map<String, Entry> after = new TreeMap<>(before);
        Path parent = relative.getParent();
        while (parent != null) {
            Entry existing = after.get(key(parent));
            if (existing != null && !existing.type().equals("directory")) throw new IOException("Write parent is not a directory");
            after.put(key(parent), new Entry("directory", ""));
            parent = parent.getParent();
        }
        Entry existing = after.get(key(relative));
        if (existing != null && !existing.type().equals("file")) throw new IOException("Write target is not a file");
        after.put(key(relative), new Entry("file", hash(content.getBytes(StandardCharsets.UTF_8))));
        return after;
    }

    private static void ordinary(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !path.toRealPath().equals(path.toAbsolutePath().normalize())) {
            throw new IOException("Links or redirected paths are not supported in durable workspaces: " + path.getFileName());
        }
    }

    static String hash(byte[] bytes) { return HexFormat.of().formatHex(digest().digest(bytes)); }

    private static String hashFile(Path file) throws IOException {
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) if (count > 0) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String key(Path path) { return path.toString().replace('\\', '/'); }
}
