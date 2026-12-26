package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class PrometheusExporterTest {

    private static final long NOW = Instant.parse("2026-11-29T12:00:00Z").toEpochMilli();

    @Test
    void textFormat() {
        List<StatsStore.RunRow> runs = List.of(
                new StatsStore.RunRow(
                        "components/billing-build/master",
                        1,
                        "components/billing-build",
                        "master",
                        false,
                        "a",
                        NOW - 3_600_000L,
                        600_000L,
                        "SUCCESS"),
                new StatsStore.RunRow(
                        "components/billing-build/master",
                        2,
                        "components/billing-build",
                        "master",
                        false,
                        "b",
                        NOW - 1_800_000L,
                        60_000L,
                        "FAILURE"));
        List<StatsStore.StageRow> stages = List.of(new StatsStore.StageRow(
                "components/billing-build/master", 1, 0, "Unit \"tests\"", "SUCCESS", 0L, 90_000L));
        List<StatsStore.AlertState> alerts = List.of(new StatsStore.AlertState(
                "streak|x",
                "streak",
                "components/billing-build",
                "Components",
                "billing",
                "main",
                "Main",
                null,
                "WARNING",
                "2 failed in a row",
                "",
                NOW,
                NOW));

        String text = PrometheusExporter.render(runs, stages, List.of(), alerts, Section.EXAMPLE, List.of(), NOW);

        assertTrue(text.contains("# TYPE ci_stability_runs_total counter\n"), text);
        assertTrue(
                text.contains(
                        "ci_stability_runs_total{view=\"components\",row=\"billing\",lane=\"main\",result=\"SUCCESS\"} 1"),
                text);
        assertTrue(
                text.contains("ci_stability_success_ratio{view=\"components\",row=\"billing\",lane=\"main\"} 0.500000"),
                text);
        assertTrue(
                text.contains(
                        "ci_stability_duration_seconds{view=\"components\",row=\"billing\",lane=\"main\",quantile=\"0.5\"} 600"),
                text);
        assertTrue(
                text.contains("ci_stability_last_run_success{view=\"components\",row=\"billing\",lane=\"main\"} 0"),
                text);
        assertTrue(text.contains("stage=\"Unit \\\"tests\\\"\",quantile=\"0.5\"} 90"), "label values escaped: " + text);
        assertTrue(
                text.contains(
                        "ci_stability_alert{view=\"components\",row=\"billing\",lane=\"main\",rule=\"streak\",level=\"WARNING\"} 1"),
                text);
        assertTrue(text.contains("ci_stability_stored_runs 2\n"), text);
    }
}
