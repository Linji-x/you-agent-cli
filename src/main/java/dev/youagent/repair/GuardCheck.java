package dev.youagent.repair;

import java.util.List;
import java.util.function.Predicate;

/** Recompile every submitted expression before final grading. No decisions rely on model text. */
public record GuardCheck(boolean compiled, int passed, int total, String detail) {
    public boolean ok() { return compiled && total > 0 && passed == total; }

    static GuardCheck evaluate(RepairTask task, String expression, boolean includeHeldOut) {
        List<RepairTask.Example> cases = includeHeldOut
                ? java.util.stream.Stream.concat(task.visible().stream(), task.heldOut().stream()).toList()
                : task.visible();
        Predicate<int[]> guard;
        try {
            guard = GuardCompiler.compile(task.params(), expression);
        } catch (IllegalArgumentException badInput) {
            return new GuardCheck(false, 0, cases.size(), badInput.getMessage());
        }
        int passed = 0;
        String first = "";
        for (var example : cases) {
            String actual;
            try {
                boolean answer = guard.test(example.values().stream().mapToInt(Integer::intValue).toArray());
                if (answer == example.expected()) {
                    passed++;
                    continue;
                }
                actual = Boolean.toString(answer);
            } catch (ArithmeticException divisionByZero) {
                actual = "ArithmeticException";
            }
            if (first.isBlank()) {
                first = task.params() + " = " + example.values() + ", expected " + example.expected() + ", got " + actual;
            }
        }
        String detail = passed == cases.size() ? "All checks passed." : "Counterexample: " + first;
        return new GuardCheck(true, passed, cases.size(), detail);
    }
}
