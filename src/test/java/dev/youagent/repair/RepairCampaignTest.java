package dev.youagent.repair;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RepairCampaignTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void pairedArmsSampleOnceThenUseEqualRetryBudgets() throws Exception {
        for (boolean reverse : List.of(true, false)) {
            var first = new AtomicInteger();
            var total = new AtomicInteger();
            var row = RepairCampaign.pair(RepairTask.find("short-year"), 101, r -> {
                total.incrementAndGet();
                if (r.history().isEmpty()) first.incrementAndGet();
                return RepairRunner.Proposal.scripted("false");
            }, reverse);
            assertEquals(1, first.get());
            assertEquals(5, total.get());
            assertEquals(3, row.binary().calls());
            assertEquals(3, row.counterexample().calls());
            assertEquals(0, RepairCampaign.summarize(List.of(row)).firstPass());
        }
    }

    @Test void bundledReplayAndBothAuditReportsMatchThePublishedEvidence() throws Exception {
        var playback = json.readTree(getClass().getResourceAsStream("/repair/replay.json"));
        assertEquals(60, playback.size());
        for (boolean grammar : List.of(false, true)) {
            Path base = Path.of("eval/results");
            var input = base.resolve("guard-" + (grammar ? "grammar-" : "") + "deepseek-r1-7b.json");
            var report = json.readValue(input.toFile(), RepairCampaign.Report.class);
            assertEquals(RepairCampaign.sha256(RepairTask.dataset()), report.datasetSha256());
            assertEquals(60, report.results().size());
            assertEquals(report.totals(), RepairCampaign.summarize(report.results()));
            var audit = json.readValue(base.resolve("audit-" + (grammar ? "grammar" : "json") + ".json").toFile(),
                    RepairCampaign.Audit.class);
            assertEquals(RepairCampaign.sha256(Files.readAllBytes(input)), audit.reportSha256());
            assertEquals(report.totals().firstPass() + report.totals().binaryPass() + report.totals().detailedPass(),
                    audit.findings().size());
            var compiled = report.results().stream().map(r -> r.binary().first())
                    .filter(r -> r != null && r.compiled()).count();
            assertEquals(grammar ? 55 : 10, compiled);
            if (grammar) for (var p : report.results()) {
                var r = p.counterexample();
                var proposals = json.treeToValue(playback.path(r.task() + "/" + r.seed()), RepairRunner.Proposal[].class);
                assertEquals(r.generations(), List.of(proposals));
            }
        }
    }
}
