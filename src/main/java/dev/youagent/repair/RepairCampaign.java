package dev.youagent.repair;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.youagent.agent.AgentResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Pair by task and seed. Replay the first sampled answer, never resample it to benefit either arm. */
public final class RepairCampaign {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final List<Integer> SEEDS = List.of(101, 211, 307, 401, 503);
    public record Pair(RepairRunner.Result binary, RepairRunner.Result counterexample) {}
    public record Totals(int pairs, int firstPass, int binaryPass, int detailedPass, int detailedOnly,
                         int binaryOnly, int publicOnly, int binaryCalls, int detailedCalls,
                         long binaryTokens, long detailedTokens) {}
    public record Report(String protocol, String datasetSha256, JsonNode model, String startedUtc,
                         String jdk, List<Pair> results, Totals totals) {}

    public record Finding(String task, int seed, String arm, BoundaryOracle audit) {}
    public record Audit(String reportSha256, List<Finding> findings) {}

    public static Audit audit(Path reportFile) throws IOException {
        replay(reportFile);
        var bytes = Files.readAllBytes(reportFile);
        var report = JSON.readValue(bytes, Report.class);
        List<Finding> results = new ArrayList<>();
        for (Pair pair : report.results()) {
            var a = pair.binary();
            if (a.first() != null && a.first().ok()) {
                results.add(new Finding(a.task(), a.seed(), "first",
                        BoundaryOracle.check(RepairTask.find(a.task()), a.generations().get(0).expression())));
            }
            for (var result : List.of(a, pair.counterexample())) {
                if (!result.accepted()) continue;
                var expression = result.attempts().get(result.attempts().size() - 1).proposal().expression();
                results.add(new Finding(result.task(), result.seed(), result.feedback(),
                        BoundaryOracle.check(RepairTask.find(result.task()), expression)));
            }
        }
        return new Audit(sha256(bytes), List.copyOf(results));
    }

    private RepairCampaign() {}

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static Pair pair(RepairTask task, int seed, RepairRunner.Model model, boolean detailedFirst) throws IOException {
        RepairRunner.Result a = run(task, seed, model, detailedFirst);
        var cached = a.generations().get(0);
        RepairRunner.Result b = run(task, seed, request -> request.history().isEmpty()
                ? cached : model.generate(request), !detailedFirst);
        return detailedFirst ? new Pair(b, a) : new Pair(a, b);
    }

    private static RepairRunner.Result run(RepairTask task, int seed, RepairRunner.Model model,
                                           boolean detailed) throws IOException {
        var result = RepairRunner.run(task, seed, model, detailed, () -> false, event -> {}, false);
        if (result.exit() == AgentResult.ExitReason.CLIENT_ERROR || result.generations().isEmpty())
            throw new IOException("Incomplete inference on " + task.id() + " seed " + seed + ". No score published.");
        return result;
    }

    static Totals summarize(List<Pair> pairs) {
        int first = 0, binary = 0, detail = 0, won = 0, lost = 0, publicOnly = 0, cb = 0, cd = 0;
        long tb = 0, td = 0;
        for (var pair : pairs) {
            var a = pair.binary();
            var b = pair.counterexample();
            if (!a.task().equals(b.task()) || a.seed() != b.seed()
                    || !a.generations().get(0).equals(b.generations().get(0)))
                throw new IllegalArgumentException("Mismatched pair");
            if (a.first() != null && a.first().ok()) first++;
            if (a.accepted()) binary++;
            if (b.accepted()) detail++;
            if (b.accepted() && !a.accepted()) won++;
            if (!b.accepted() && a.accepted()) lost++;
            if (b.exit() == AgentResult.ExitReason.TOOL_CONDITION && !b.accepted()) publicOnly++;
            cb += a.calls();
            cd += b.calls();
            tb += tokens(a);
            td += tokens(b);
        }
        return new Totals(pairs.size(), first, binary, detail, won, lost, publicOnly, cb, cd, tb, td);
    }

    private static long tokens(RepairRunner.Result result) {
        return result.generations().stream().mapToLong(g -> (long) g.promptTokens() + g.generatedTokens()).sum();
    }

    public static void evaluate(Path workspace, Path model, Path destination) throws IOException {
        if (Files.exists(destination)) throw new IOException("Choose a new report path.");
        List<Pair> pairs = new ArrayList<>();
        String started = Instant.now().toString();
        JsonNode metadata;
        try (var local = new LocalModel(workspace.resolve("scripts/guard_model.py"), model)) {
            metadata = local.metadata();
            System.out.println("Model " + metadata.path("model").asText());
            for (var task : RepairTask.ALL) {
                for (int seed : SEEDS) {
                    var row = pair(task, seed, local, pairs.size() % 2 == 1);
                    pairs.add(row);
                    System.out.printf("%d/%d %s %d first=%b binary=%b detailed=%b%n", pairs.size(),
                            SEEDS.size() * RepairTask.ALL.size(), task.id(), seed,
                            row.binary().first() != null && row.binary().first().ok(),
                            row.binary().accepted(), row.counterexample().accepted());
                }
            }
        }
        Report report = new Report("guard-v1", sha256(RepairTask.dataset()), metadata, started,
                Runtime.version().toString(), List.copyOf(pairs), summarize(pairs));
        Files.createDirectories(destination.toAbsolutePath().getParent());
        Files.writeString(destination, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report)
                .replace("\r\n", "\n") + "\n", java.nio.file.StandardOpenOption.CREATE_NEW);
        System.out.println(report.totals());
    }

    /** Recompile and compare every historical decision without loading any model. */
    public static Totals replay(Path reportFile) throws IOException {
        if (Files.size(reportFile) > 8_000_000) throw new IOException("Report too large.");
        var report = JSON.readValue(reportFile.toFile(), Report.class);
        if (!"guard-v1".equals(report.protocol()) || !sha256(RepairTask.dataset()).equals(report.datasetSha256())
                || report.results().size() != RepairTask.ALL.size() * SEEDS.size())
            throw new IOException("Wrong protocol, dataset or sample count");
        int i = 0;
        for (RepairTask task : RepairTask.ALL) {
            for (int seed : SEEDS) {
                Pair row = report.results().get(i++);
                replayRow(task, seed, row.binary(), false);
                replayRow(task, seed, row.counterexample(), true);
            }
        }
        var totals = summarize(report.results());
        if (!totals.equals(report.totals())) throw new IOException("Invalid report totals");
        return totals;
    }

    private static void replayRow(RepairTask task, int seed, RepairRunner.Result expected, boolean detailed) throws IOException {
        var proposals = expected.generations().iterator();
        var actual = run(task, seed, r -> proposals.next(), detailed);
        if (proposals.hasNext() || expected.audit() != null || !expected.task().equals(task.id()) || seed != expected.seed()
                || !expected.feedback().equals(actual.feedback()) || expected.exit() != actual.exit()
                || !expected.attempts().equals(actual.attempts()) || !expected.initial().equals(actual.initial())
                || !java.util.Objects.equals(expected.first(), actual.first())
                || !java.util.Objects.equals(expected.last(), actual.last()) || expected.accepted() != actual.accepted()) {
            throw new IOException("Replay mismatch on " + task.id() + " seed " + seed);
        }
    }
}
