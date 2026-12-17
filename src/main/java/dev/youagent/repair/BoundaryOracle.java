package dev.youagent.repair;

import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * Independent post-hoc audit added after guard-v1. No generated inputs or oracle outputs
 * are available to the model or its tool. Finite grids are not a proof over all integers.
 */
public record BoundaryOracle(int checked, int failures, String firstMismatch) {
    private static final int MIN = Integer.MIN_VALUE, MAX = Integer.MAX_VALUE;
    private static final int[] SIGNED = {MIN, MIN + 1, -65536, -10, -2, -1, 0, 1, 2, 3, 7, 10, 65536, MAX - 1, MAX};
    private static final int[] NATURAL = {0, 1, 2, 3, 4, 5, 7, 8, 16, 76, 65535, MAX - 1, MAX};

    public boolean passed() { return checked > 0 && failures == 0; }

    static BoundaryOracle check(RepairTask task, String expression) {
        var candidate = GuardCompiler.compile(task.params(), expression);
        int[][] axes = switch (task.id()) {
            case "gcd-zero" -> new int[][]{SIGNED, SIGNED};
            case "zip-size" -> new int[][]{NATURAL, NATURAL};
            case "base64-wrap" -> new int[][]{SIGNED, NATURAL};
            case "short-year" -> new int[][]{new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 16, 32, 100, MAX}};
            case "hex-width" -> new int[][]{IntStream.rangeClosed(1, 20).toArray(), IntStream.rangeClosed(1, 15).toArray()};
            case "root-sign" -> new int[][]{{-1, 0, 1}, {-1, 0, 1}};
            case "zone-offset" -> new int[][]{IntStream.rangeClosed(-25, 25).toArray(), IntStream.rangeClosed(-61, 61).toArray()};
            case "link-mode" -> new int[][]{IntStream.range(0, 65536).toArray()};
            case "page-range", "quota" -> new int[][]{SIGNED, SIGNED, SIGNED};
            case "booking" -> new int[][]{SIGNED, SIGNED, SIGNED, SIGNED};
            case "retry-policy" -> new int[][]{{0, 200, 401, 428, 429, 430, 499, 500, 501, 502, 503, 504, 505,
                    506, 510, 599, 600, MAX}, {-1, 0, 1, 2}, {-1, 0, 1, 2, 3, 4, MAX}};
            default -> throw new IllegalArgumentException("No reference contract");
        };
        if (task.params().size() != axes.length) throw new IllegalArgumentException("Changed parameter signature");
        int count = 1;
        for (var axis : axes) count = Math.multiplyExact(count, axis.length);
        var values = new int[axes.length];
        int failed = 0;
        String mismatch = "";
        for (int index = 0; index < count; index++) {
            int cursor = index;
            for (int j = axes.length - 1; j >= 0; j--) {
                values[j] = axes[j][cursor % axes[j].length];
                cursor /= axes[j].length;
            }
            boolean expected = reference(task.id(), values);
            String actual;
            try {
                boolean found = candidate.test(values);
                if (found == expected) continue;
                actual = Boolean.toString(found);
            } catch (ArithmeticException e) { actual = "ArithmeticException"; }
            if (failed++ == 0) mismatch = task.params() + " = " + Arrays.toString(values)
                    + ", expected " + expected + ", got " + actual;
        }
        return new BoundaryOracle(count, failed, mismatch);
    }

    static boolean reference(String id, int[] v) {
        long a = v[0], b = v.length > 1 ? v[1] : 0, c = v.length > 2 ? v[2] : 0;
        return switch (id) {
            case "gcd-zero" -> a * b == 0L;
            case "zip-size" -> b - a > 0;
            case "base64-wrap" -> a > 0 && b > 0;
            case "short-year" -> a == 2;
            case "hex-width" -> 4L * (a - 1) + (32 - Integer.numberOfLeadingZeros(v[1])) > 31;
            case "root-sign" -> (a > 0 && b > 0) || (a < 0 && b < 0);
            case "zone-offset" -> Math.abs(a) < 24 && Math.abs(b) < 60 && !(a > 0 && b < 0);
            case "link-mode" -> ((a >>> 12) & 15) == 10;
            case "page-range" -> Math.min(b, c) >= 0 && b + c <= a;
            case "booking" -> Math.max(a, c) < Math.min(b, v[3]);
            case "quota" -> b >= 0 && c > 0 && b + c <= a;
            case "retry-policy" -> b == 1 && c >= 0 && c < 3
                    && (a == 429 || a / 100 == 5 && a != 501 && a != 505);
            default -> throw new IllegalArgumentException("Unknown contract");
        };
    }
}
