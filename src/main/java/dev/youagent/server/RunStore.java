package dev.youagent.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.agent.AgentEvent;
import dev.youagent.repair.RepairCampaign;
import dev.youagent.repair.RepairRunner;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Single-owner SQLite queue. Only short transitions hold the connection monitor.
 * Decisions and their event are committed atomically. Inference and javac never run inside it.
 */
public final class RunStore implements AutoCloseable {
    public enum State {
        QUEUED, RUNNING, CANCELLED, ACCEPTED, REJECTED, FAILED, INTERRUPTED;
        public boolean terminal() { return this != QUEUED && this != RUNNING; }
    }
    public enum Mode { DEMO, OVERFIT, CLAIM, LOCAL, REPLAY }
    public record Spec(String task, Mode mode, int seed) {}
    public record Run(String id, Spec spec, State state, long createdAt, long updatedAt,
                      long revision, RepairRunner.Result result) {}
    public record Event(long seq, String type, int round, String invocation, String message, long time) {}
    public record Admission(Run run, boolean created) {}
    public static final class Conflict extends RuntimeException {}
    public static final class Busy extends RuntimeException {}
    public static final class Missing extends RuntimeException {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Connection db;
    private final FileChannel channel;
    private final FileLock lock;
    private final int capacity;

    public RunStore(Path path, int capacity) throws SQLException, IOException {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        Files.createDirectories(path.toAbsolutePath().getParent());
        channel = FileChannel.open(path.resolveSibling(path.getFileName() + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            lock = channel.tryLock();
            if (lock == null) throw new IOException("Another service owns the run database");
            db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath().normalize());
        } catch (OverlappingFileLockException alreadyOwned) {
            channel.close();
            throw new IOException("Another service owns the run database", alreadyOwned);
        } catch (IOException | SQLException | RuntimeException failed) {
            channel.close();
            throw failed;
        }
        try {
            initialize();
        } catch (SQLException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private void initialize() throws SQLException {
        try (var statement = db.createStatement()) {
            statement.execute("PRAGMA busy_timeout=3000");
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=FULL");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS runs (
                      id TEXT PRIMARY KEY, request_key TEXT NOT NULL UNIQUE, fingerprint TEXT NOT NULL,
                      task TEXT NOT NULL, mode TEXT NOT NULL, seed INTEGER NOT NULL, state TEXT NOT NULL,
                      created INTEGER NOT NULL, updated INTEGER NOT NULL,
                      revision INTEGER NOT NULL DEFAULT 0, result TEXT)
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS waiting ON runs(state, created)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS events (
                      run TEXT NOT NULL REFERENCES runs(id), seq INTEGER NOT NULL, type TEXT NOT NULL,
                      round INTEGER NOT NULL, invocation TEXT NOT NULL, message TEXT NOT NULL, time INTEGER NOT NULL,
                      PRIMARY KEY (run, seq))
                    """);
        }
        transaction(() -> {
            var abandoned = new ArrayList<String>();
            try (var s = db.createStatement(); var rows = s.executeQuery("SELECT id FROM runs WHERE state='RUNNING'")) {
                while (rows.next()) abandoned.add(rows.getString(1));
            }
            for (String id : abandoned) transition(id, State.RUNNING, State.INTERRUPTED, null);
            return null;
        });
    }

    @FunctionalInterface private interface Operation<T> { T run() throws SQLException; }

    private synchronized <T> T transaction(Operation<T> work) throws SQLException {
        db.setAutoCommit(false);
        try {
            T result = work.run();
            db.commit();
            return result;
        } catch (SQLException | RuntimeException failure) {
            db.rollback();
            throw failure;
        } finally {
            db.setAutoCommit(true);
        }
    }

    public Admission admit(String key, Spec spec) throws SQLException {
        if (key == null || !key.matches("[a-zA-Z0-9._:-]{1,96}")) throw new IllegalArgumentException("Invalid Idempotency-Key");
        String fingerprint = RepairCampaign.sha256(encode(spec).getBytes(StandardCharsets.UTF_8));
        return transaction(() -> {
            try (var q = db.prepareStatement("SELECT id,fingerprint FROM runs WHERE request_key=?")) {
                q.setString(1, key);
                try (var row = q.executeQuery()) {
                    if (row.next()) {
                        if (!fingerprint.equals(row.getString(2))) throw new Conflict();
                        return new Admission(get(row.getString(1)), false);
                    }
                }
            }
            try (var count = db.createStatement();
                 var row = count.executeQuery("SELECT COUNT(*) FROM runs WHERE state IN ('QUEUED','RUNNING')")) {
                if (row.next() && row.getInt(1) >= capacity) throw new Busy();
            }
            String id = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            try (var q = db.prepareStatement("""
                    INSERT INTO runs(id, request_key, fingerprint, task, mode, seed, state, created, updated)
                    VALUES (?,?,?,?,?,?,'QUEUED',?,?)
                    """)) {
                q.setString(1, id);
                q.setString(2, key);
                q.setString(3, fingerprint);
                q.setString(4, spec.task());
                q.setString(5, spec.mode().name());
                q.setInt(6, spec.seed());
                q.setLong(7, now);
                q.setLong(8, now);
                q.executeUpdate();
            }
            append(id, "QUEUED", 0, "", "");
            return new Admission(get(id), true);
        });
    }

    public Run claim() throws SQLException {
        return transaction(() -> {
            String id;
            try (var s = db.createStatement(); var row = s.executeQuery(
                    "SELECT id FROM runs WHERE state='QUEUED' ORDER BY created,rowid LIMIT 1")) {
                if (!row.next()) return null;
                id = row.getString(1);
            }
            return transition(id, State.QUEUED, State.RUNNING, null) ? get(id) : null;
        });
    }

    public Run cancel(String id) throws SQLException {
        return transaction(() -> {
            var current = get(id);
            if (!current.state().terminal()) transition(id, current.state(), State.CANCELLED, null);
            return get(id);
        });
    }

    public boolean finish(String id, RepairRunner.Result result) throws SQLException {
        return transaction(() -> {
            if (result != null) {
                var spec = get(id).spec();
                if (!spec.task().equals(result.task()) || spec.seed() != result.seed())
                    throw new IllegalArgumentException("result does not belong to the run");
            }
            State state = result == null || result.exit() == dev.youagent.agent.AgentResult.ExitReason.CLIENT_ERROR
                    ? State.FAILED : result.accepted() ? State.ACCEPTED : State.REJECTED;
            return transition(id, State.RUNNING, state, result);
        });
    }

    private boolean transition(String id, State expected, State target, RepairRunner.Result result) throws SQLException {
        try (var q = db.prepareStatement("UPDATE runs SET state=?,result=? WHERE id=? AND state=?")) {
            q.setString(1, target.name());
            q.setString(2, result == null ? null : encode(result));
            q.setString(3, id);
            q.setString(4, expected.name());
            if (q.executeUpdate() != 1) return false;
        }
        append(id, target.name(), 0, "", "");
        return true;
    }

    public void record(String id, AgentEvent event) throws SQLException {
        transaction(() -> {
            if (get(id).state() == State.RUNNING) {
                // A provider exception may include environment details. Persist only public tool evidence.
                String message = switch (event.type()) {
                    case TOOL_CALL, TOOL_RESULT -> event.detail();
                    case TERMINATED -> event.name();
                    default -> "";
                };
                append(id, event.type().name(), event.round(), event.invocationId(), message);
            }
            return null;
        });
    }

    private void append(String id, String type, int round, String invocation, String message) throws SQLException {
        long now = System.currentTimeMillis();
        try (var q = db.prepareStatement("UPDATE runs SET revision=revision+1,updated=? WHERE id=?")) {
            q.setLong(1, now);
            q.setString(2, id);
            if (q.executeUpdate() != 1) throw new Missing();
        }
        try (var q = db.prepareStatement(
                "INSERT INTO events(run,seq,type,round,invocation,message,time) SELECT id,revision,?,?,?,?,? FROM runs WHERE id=?")) {
            q.setString(1, type);
            q.setInt(2, round);
            q.setString(3, invocation);
            q.setString(4, message.substring(0, Math.min(1024, message.length())));
            q.setLong(5, now);
            q.setString(6, id);
            if (q.executeUpdate() != 1) throw new Missing();
        }
    }

    public synchronized Run get(String id) throws SQLException {
        try (var q = db.prepareStatement("SELECT * FROM runs WHERE id=?")) {
            q.setString(1, id);
            try (var row = q.executeQuery()) {
                if (!row.next()) throw new Missing();
                String saved = row.getString("result");
                var spec = new Spec(row.getString("task"), Mode.valueOf(row.getString("mode")), row.getInt("seed"));
                return new Run(id, spec, State.valueOf(row.getString("state")), row.getLong("created"),
                        row.getLong("updated"), row.getLong("revision"),
                        saved == null ? null : JSON.readValue(saved, RepairRunner.Result.class));
            } catch (IOException invalid) { throw new SQLException("Invalid result in store", invalid); }
        }
    }

    public synchronized List<Run> recent() throws SQLException {
        var results = new ArrayList<Run>();
        try (var s = db.createStatement(); var rows = s.executeQuery(
                "SELECT id FROM runs ORDER BY created DESC,rowid DESC LIMIT 20")) {
            while (rows.next()) results.add(get(rows.getString(1)));
        }
        return List.copyOf(results);
    }

    public synchronized List<Event> events(String id, long after) throws SQLException {
        if (after < 0 || after > get(id).revision()) throw new IllegalArgumentException("Invalid event cursor");
        var events = new ArrayList<Event>();
        try (var q = db.prepareStatement("SELECT * FROM events WHERE run=? AND seq>? ORDER BY seq LIMIT 64")) {
            q.setString(1, id);
            q.setLong(2, after);
            try (var row = q.executeQuery()) {
                while (row.next()) {
                    events.add(new Event(row.getLong("seq"), row.getString("type"), row.getInt("round"),
                            row.getString("invocation"), row.getString("message"), row.getLong("time")));
                }
            }
        }
        return List.copyOf(events);
    }

    private static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
    }

    @Override public synchronized void close() throws SQLException, IOException {
        try { db.close(); }
        finally {
            try { if (lock.isValid()) lock.release(); }
            finally { channel.close(); }
        }
    }
}
