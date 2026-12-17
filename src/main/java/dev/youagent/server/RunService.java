package dev.youagent.server;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.repair.RepairCampaign;
import dev.youagent.repair.RepairRunner;
import dev.youagent.repair.RepairTask;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.youagent.server.RunStore.*;

/** The database is the only queue. Wakeups are hints, recovered QUEUED rows are always eligible. */
public final class RunService implements AutoCloseable {
    private final RunStore store;
    private final ExecutorService pool;
    private final int workers;
    private final Semaphore wakeup = new Semaphore(0);
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final RepairRunner.Model local;
    private final Map<String, List<RepairRunner.Proposal>> replay;

    public RunService(RunStore store, int workers, RepairRunner.Model local) throws IOException {
        if (workers < 1 || workers > 8) throw new IllegalArgumentException("choose 1..8 workers");
        this.store = store;
        this.workers = workers;
        this.local = local;
        try (var in = RunService.class.getResourceAsStream("/repair/replay.json")) {
            replay = in == null ? Map.of() : new ObjectMapper().readValue(in, new TypeReference<>() {});
        }
        pool = Executors.newFixedThreadPool(workers, job -> {
            Thread thread = new Thread(job, "repair-worker");
            thread.setDaemon(true);
            return thread;
        });
        for (int i = 0; i < workers; i++) pool.submit(this::worker);
    }

    public record Catalog(List<RepairTask.View> tasks, boolean local, boolean replay, List<Integer> seeds) {}

    public Catalog catalog() {
        return new Catalog(RepairTask.ALL.stream().map(RepairTask::view).toList(),
                local != null, !replay.isEmpty(), RepairCampaign.SEEDS);
    }

    public Admission submit(String key, Spec spec) throws SQLException {
        if (spec == null || spec.mode() == null || !RepairCampaign.SEEDS.contains(spec.seed()))
            throw new IllegalArgumentException("Use a supported mode and seed");
        RepairTask.find(spec.task());
        if (spec.mode() == Mode.LOCAL && local == null) throw new IllegalArgumentException("Local model not configured");
        if (spec.mode() == Mode.REPLAY && !replay.containsKey(index(spec))) throw new IllegalArgumentException("No recording");
        if ((spec.mode() == Mode.DEMO || spec.mode() == Mode.OVERFIT) && !"short-year".equals(spec.task()))
            throw new IllegalArgumentException("Use short-year for this demo");
        if (stopping.get()) throw new Busy();
        var admission = store.admit(key, spec);
        if (admission.created() && wakeup.availablePermits() < workers) wakeup.release();
        return admission;
    }

    private static String index(Spec spec) { return spec.task() + "/" + spec.seed(); }

    private RepairRunner.Model model(Spec spec) {
        return switch (spec.mode()) {
            case LOCAL -> java.util.Objects.requireNonNull(local, "No local model after restart");
            case CLAIM -> request -> RepairRunner.Proposal.scripted("");
            case DEMO -> request -> RepairRunner.Proposal.scripted(
                    request.history().isEmpty() ? "width <= 2" : "width == 2");
            case OVERFIT -> request -> RepairRunner.Proposal.scripted("width > 1 && width < 4");
            case REPLAY -> request -> replay.get(index(spec)).get(request.history().size());
        };
    }

    private void worker() {
        while (!stopping.get()) {
            Run current = null;
            try {
                current = store.claim();
                if (current == null) {
                    wakeup.tryAcquire(1, TimeUnit.SECONDS);
                    continue;
                }
                execute(current);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            } catch (SQLException | RuntimeException failure) {
                System.err.println("Repair worker failed: " + failure.getClass().getSimpleName());
                if (current != null && !stopping.get()) {
                    try { store.finish(current.id(), null); }
                    catch (SQLException persistenceFailure) { System.err.println("Unable to commit failure state"); }
                }
                if (current == null) java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(250));
            }
        }
    }

    private void execute(Run current) throws SQLException {
        String id = current.id();
        Spec spec = current.spec();
        var result = RepairRunner.run(RepairTask.find(spec.task()), spec.seed(), model(spec), true, () -> {
            try { return stopping.get() || store.get(id).state() != State.RUNNING; }
            catch (SQLException failure) { throw new IllegalStateException(failure); }
        }, event -> {
            try { store.record(id, event); }
            catch (SQLException failure) { throw new IllegalStateException(failure); }
        });
        // Closing preserves RUNNING evidence. Next startup marks it INTERRUPTED without replaying any model calls.
        if (!stopping.get()) store.finish(id, result);
    }

    public Run get(String id) throws SQLException { return store.get(id); }
    public List<Run> recent() throws SQLException { return store.recent(); }
    public List<Event> events(String id, long after) throws SQLException { return store.events(id, after); }
    public Run cancel(String id) throws SQLException { return store.cancel(id); }

    @Override public void close() {
        if (stopping.compareAndSet(false, true)) {
            pool.shutdownNow();
            try {
                if (!pool.awaitTermination(6, TimeUnit.SECONDS))
                    System.err.println("Outstanding work will be marked interrupted on restart");
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
}
