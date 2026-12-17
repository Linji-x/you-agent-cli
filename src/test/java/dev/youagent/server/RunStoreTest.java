package dev.youagent.server;

import dev.youagent.agent.AgentEvent;
import dev.youagent.repair.RepairRunner;
import dev.youagent.repair.RepairTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.youagent.server.RunStore.*;
import static org.junit.jupiter.api.Assertions.*;

class RunStoreTest {
    static final Spec SPEC = new Spec("short-year", Mode.DEMO, 101);
    @TempDir Path temp;

    @Test void simultaneousSameKeySubmissionAndClaimsHaveOneWinner() throws Exception {
        try (var store = new RunStore(temp.resolve("runs.db"), 1)) {
            var submissions = race(32, () -> store.admit("aa", SPEC));
            assertEquals(1, submissions.stream().filter(Admission::created).count());
            assertEquals(1, submissions.stream().map(r -> r.run().id()).distinct().count());
            assertEquals(1, store.recent().size());
            assertEquals(1, race(12, store::claim).stream().filter(java.util.Objects::nonNull).count());
            var seen = store.admit("aa", SPEC);
            assertFalse(seen.created());
            assertEquals(State.RUNNING, seen.run().state());
            assertThrows(Conflict.class, () -> store.admit("aa", new Spec("short-year", Mode.OVERFIT, 101)));
            assertThrows(Busy.class, () -> store.admit("bb", SPEC));
            assertEquals(State.CANCELLED, store.cancel(seen.run().id()).state());
            assertTrue(store.admit("bb", SPEC).created());
        }
    }

    @Test void reopeningLeavesQueuedWorkAloneAndNeverBlindlyRerunsAnInterruptedJob() throws Exception {
        var path = temp.resolve("runs.db");
        String first, next;
        try (var store = new RunStore(path, 2)) {
            first = store.admit("a", SPEC).run().id();
            next = store.admit("b", SPEC).run().id();
            assertEquals(first, store.claim().id());
            assertThrows(IOException.class, () -> new RunStore(path, 2));
            store.record(first, new AgentEvent(AgentEvent.Type.TERMINATED, 1, "CLIENT_ERROR", "provider-secret", false));
        }
        try (var store = new RunStore(path, 2)) {
            assertEquals(State.INTERRUPTED, store.get(first).state());
            assertFalse(store.admit("a", SPEC).created());
            assertEquals(next, store.claim().id());
            assertNull(store.claim());
            var events = store.events(first, 1);
            assertEquals(List.of("RUNNING", "TERMINATED", "INTERRUPTED"), events.stream().map(Event::type).toList());
            assertFalse(events.toString().contains("provider-secret"));
            assertEquals(4, store.get(first).revision());
            assertThrows(IllegalArgumentException.class, () -> store.events(first, 10));
        }
    }

    @Test void lateResultsAndEventsCannotResurrectCancelledWork() throws Exception {
        var result = RepairRunner.run(RepairTask.find(SPEC.task()), 101,
                req -> RepairRunner.Proposal.scripted("width == 2"), true, () -> false, e -> {});
        assertTrue(result.accepted());
        try (var store = new RunStore(temp.resolve("runs.db"), 2)) {
            var cancelled = store.admit("a", SPEC).run();
            store.claim();
            store.cancel(cancelled.id());
            assertFalse(store.finish(cancelled.id(), result));
            store.record(cancelled.id(), new AgentEvent(AgentEvent.Type.TOOL_RESULT, 1, "tool", "late", true));
            assertEquals(3, store.events(cancelled.id(), 0).size());
            assertNull(store.get(cancelled.id()).result());
            var complete = store.admit("b", SPEC).run();
            store.claim();
            assertTrue(store.finish(complete.id(), result));
            assertFalse(store.finish(complete.id(), null));
            assertEquals(State.ACCEPTED, store.cancel(complete.id()).state());
            assertEquals(result, store.get(complete.id()).result());
        }
    }

    @Test void databaseRollbackAlsoRemovesTheStatusChangeIfEventInsertFails() throws Exception {
        var path = temp.resolve("runs.db");
        try (var store = new RunStore(path, 1)) {
            String id = store.admit("a", SPEC).run().id();
            try (var extra = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var q = extra.createStatement()) {
                q.execute("CREATE TRIGGER test_fail BEFORE INSERT ON events BEGIN SELECT RAISE(ABORT,'stop'); END");
                assertThrows(java.sql.SQLException.class, store::claim);
                assertEquals(State.QUEUED, store.get(id).state());
                assertEquals(1, store.get(id).revision());
                assertEquals(1, store.events(id, 0).size());
                q.execute("DROP TRIGGER test_fail");
                assertEquals(id, store.claim().id());
            }
        }
    }

    private static <T> List<T> race(int n, Callable<T> op) throws Exception {
        var pool = Executors.newFixedThreadPool(n);
        var ready = new CountDownLatch(n);
        var go = new CountDownLatch(1);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<T>>();
            for (int i = 0; i < n; i++) futures.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return op.call();
            }));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            List<T> results = new ArrayList<>();
            for (var f : futures) results.add(f.get(10, TimeUnit.SECONDS));
            return results;
        } finally { pool.shutdownNow(); }
    }
}
