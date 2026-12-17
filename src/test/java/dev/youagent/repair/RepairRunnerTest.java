package dev.youagent.repair;

import dev.youagent.agent.AgentEvent;
import dev.youagent.agent.AgentResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RepairRunnerTest {
    static final Map<String,String> FIXES = Map.ofEntries(
            Map.entry("gcd-zero", "left == 0 || right == 0"),
            Map.entry("zip-size", "actual < expected"),
            Map.entry("base64-wrap", "lineWidth > 0 && written > 0"),
            Map.entry("short-year", "width == 2"),
            Map.entry("hex-width", "digits > 8 || (digits == 8 && leading > 7)"),
            Map.entry("root-sign", "loSign * hiSign > 0"),
            Map.entry("zone-offset", "hours >= -23 && hours <= 23 && minutes >= -59 && minutes <= 59 && (hours <= 0 || minutes >= 0)"),
            Map.entry("link-mode", "(mode & 61440) == 40960"),
            Map.entry("page-range", "size >= 0 && start >= 0 && count >= 0 && start <= size - count"),
            Map.entry("booking", "a < b && c < d && a < d && c < b"),
            Map.entry("quota", "paid >= 0 && refunded >= 0 && requested > 0 && requested <= paid - refunded"),
            Map.entry("retry-policy", "safe == 1 && attempts >= 0 && attempts < 3 && (status == 429 || (status >= 500 && status < 600 && status != 501 && status != 505))"));

    @Test void everyTaskHasARealRegressionControlsAndAnIndependentlyCompiledWitness() {
        assertEquals(12, RepairTask.ALL.size());
        for (var task : RepairTask.ALL) {
            var broken = GuardCheck.evaluate(task, task.buggy(), false);
            assertTrue(broken.compiled(), task.id());
            assertTrue(broken.passed() > 0 && !broken.ok(), task.id());
            assertTrue(GuardCheck.evaluate(task, FIXES.get(task.id()), true).ok(), task.id());
            assertTrue(BoundaryOracle.check(task, FIXES.get(task.id())).passed(), task.id());
            for (var sample : java.util.stream.Stream.concat(task.visible().stream(), task.heldOut().stream()).toList()) {
                assertEquals(sample.expected(), BoundaryOracle.reference(task.id(),
                        sample.values().stream().mapToInt(Integer::intValue).toArray()), task.id() + sample);
            }
            var inputs = java.util.stream.Stream.concat(task.visible().stream(), task.heldOut().stream())
                    .map(RepairTask.Example::values).toList();
            assertEquals(inputs.size(), inputs.stream().distinct().count(), task.id());
        }
    }

    @Test void riskyOrInvalidExpressionsNeverBecomeSource() {
        var task = RepairTask.find("gcd-zero");
        for (String unsafe : List.of("Runtime.getRuntime().exit(0)", "true; return false", "true //",
                "x > 0", "left++ == right", "left = 4", "false /* */", "new int[50]", "a()",
                "left > 0 ? true : false", "\\u0074rue", "(".repeat(30) + "true" + ")".repeat(30),
                "left < 0".repeat(100), "left == 010")) {
            assertThrows(IllegalArgumentException.class, () -> GuardCompiler.normalize(unsafe, task.params()), unsafe);
        }
        assertFalse(GuardCheck.evaluate(task, "left + right", true).compiled());
        assertFalse(GuardCheck.evaluate(task, "1 / left == 0", true).ok());
        assertTrue(GuardCheck.evaluate(task, "1L * left * right == 0", true).ok());
    }

    @Test void aPassingV1PatchMustStillSurviveTheIndependentOverflowGrid() {
        var task = RepairTask.find("page-range");
        var checked = RepairRunner.run(task, 101,
                r -> RepairRunner.Proposal.scripted("start >= 0 && count >= 0 && start + count <= size && size - start >= 0"),
                true, () -> false, e -> {});
        assertTrue(checked.last().ok());
        assertFalse(checked.accepted());
        assertFalse(checked.audit().passed());
        assertTrue(checked.audit().failures() > 0);
        assertEquals(3375, checked.audit().checked());
    }

    @Test void emptyClaimsAndPublicOnlySuccessAreRejected() {
        var task = RepairTask.find("short-year");
        var claim = RepairRunner.run(task, 1, r -> RepairRunner.Proposal.scripted(""), true, () -> false, e -> {});
        assertEquals(AgentResult.ExitReason.COMPLETED, claim.exit());
        assertFalse(claim.accepted());
        assertNull(claim.last());
        var overfit = RepairRunner.run(task, 1, r -> RepairRunner.Proposal.scripted("width > 1 && width < 4"),
                true, () -> false, e -> {});
        assertEquals(1, overfit.calls());
        assertTrue(overfit.attempts().get(0).visible().ok());
        assertFalse(overfit.last().ok());
        assertFalse(overfit.accepted());
        assertTrue(overfit.last().detail().contains("[3]"));
    }

    @Test void controlledFeedbackAndEventCorrelation() {
        var task = RepairTask.find("gcd-zero");
        for (boolean detailed : List.of(true, false)) {
            var events = new ArrayList<AgentEvent>();
            var result = RepairRunner.run(task, 71, r -> {
                if (r.history().isEmpty()) return RepairRunner.Proposal.scripted(r.buggy());
                assertEquals(72, r.seed());
                assertEquals(detailed, r.history().get(0).feedback().contains("65536"));
                assertFalse(r.history().toString().contains("131072"));
                return RepairRunner.Proposal.scripted(FIXES.get(task.id()));
            }, detailed, () -> false, events::add);
            assertTrue(result.accepted());
            assertFalse(result.first().ok());
            assertTrue(result.last().ok());
            assertEquals(2, result.calls());
            assertEquals(events.get(2).invocationId(), events.get(3).invocationId());
            assertNotEquals(events.get(2).invocationId(), events.get(6).invocationId());
            for (int i = 0; i < events.size(); i++) assertEquals(i + 1L, events.get(i).sequence());
        }
    }

    @Test void noToolCanRunAfterCancellationAndFailuresStayBounded() {
        var task = RepairTask.find("gcd-zero");
        var cancelled = new AtomicBoolean();
        var stopped = RepairRunner.run(task, 9, r -> {
            cancelled.set(true);
            return RepairRunner.Proposal.scripted(FIXES.get(task.id()));
        }, true, cancelled::get, e -> {});
        assertEquals(AgentResult.ExitReason.CANCELLED, stopped.exit());
        assertFalse(stopped.accepted());
        assertEquals(1, stopped.calls());
        assertTrue(stopped.attempts().isEmpty());
        var exhausted = RepairRunner.run(task, 5, r -> RepairRunner.Proposal.scripted("false"),
                true, () -> false, e -> {});
        assertEquals(RepairRunner.BUDGET, exhausted.calls());
        assertEquals(AgentResult.ExitReason.REPEATED_FAILURE, exhausted.exit());
        assertFalse(exhausted.accepted());
    }
}
