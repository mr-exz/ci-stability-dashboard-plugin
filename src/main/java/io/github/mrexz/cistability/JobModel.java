package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * The drill-down of one project (a multibranch project or a plain job): {@code /ci-stability/job.json}.
 *
 * <p>Per lane (Main, Release, PR, Dev — the view's lane rules): the run cells over the shared schedule, KPI
 * tiles, the branches, per-stage trend cells, and every stored run of the window with its stages (a Stage View
 * across all runs the store holds, deleted ones included).
 *
 * <p>Stage cells use the same {@link DashboardModel.Acc} as runs: a stage execution counts as a run of that
 * stage, its duration feeds mean/median/p90 when the stage succeeded, FAILED counts as a failure. Stages that
 * did not execute (skipped, still running) are not counted. The coverage of a stage cell is the coverage of
 * its lane.
 */
final class JobModel {

    /** Most runs listed per lane (newest first). */
    static final int MAX_RUNS = 500;

    private JobModel() {}

    @CheckForNull
    static String stageResult(@NonNull String status) {
        return switch (status) {
            case "SUCCESS" -> "SUCCESS";
            case "FAILED" -> "FAILURE";
            case "UNSTABLE" -> "UNSTABLE";
            case "ABORTED" -> "ABORTED";
            default -> null; // NOT_EXECUTED, IN_PROGRESS, PAUSED_PENDING_INPUT
        };
    }

    /** Null when no view tracks the project. */
    @CheckForNull
    static JSONObject compute(
            @NonNull String project,
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.StageRow> stages,
            @NonNull List<Section> sections,
            long nowMs,
            @NonNull DashboardModel.Schedule schedule) {
        Section view = Section.of(sections, project);
        if (view == null) {
            return null;
        }
        String row = view.rowLabel(project);
        List<DashboardModel.Column> cols = schedule.columns(nowMs);
        long windowStart = cols.get(0).startMs();

        Map<String, List<StatsStore.StageRow>> stagesByRun = new HashMap<>();
        for (StatsStore.StageRow s : stages) {
            stagesByRun
                    .computeIfAbsent(s.job() + "#" + s.number(), k -> new ArrayList<>())
                    .add(s);
        }

        Map<String, List<StatsStore.RunRow>> byLane = new LinkedHashMap<>();
        for (StatsStore.RunRow r : runs) {
            Section.Lane lane = view.lane(r.branch(), r.pr());
            if (lane != null) {
                byLane.computeIfAbsent(lane.key(), k -> new ArrayList<>()).add(r);
            }
        }

        JSONArray lanesJson = new JSONArray();
        for (Section.Lane lane : DashboardModel.lanesPresent(view, byLane.keySet())) {
            List<StatsStore.RunRow> laneRuns = byLane.get(lane.key());
            String[] states = DashboardModel.laneCoverage(laneRuns, cols);

            JSONObject lj = DashboardModel.laneJson(lane);
            lj.put("cells", DashboardModel.cellsJson(DashboardModel.cells(laneRuns, cols), states));
            lj.put("kpi", DashboardModel.kpi(laneRuns, nowMs, schedule));
            lj.put("branches", branches(laneRuns));
            lj.put("stages", stageTrends(laneRuns, stagesByRun, cols, states));
            lj.put("runs", runList(laneRuns, stagesByRun, windowStart));
            lanesJson.add(lj);
        }

        JSONObject out = new JSONObject();
        out.put("generated_ms", nowMs);
        out.put("schedule", schedule.key);
        out.put("period", schedule.json(nowMs));
        out.put("project", project);
        out.put("row", row);
        out.put("view", view.id());
        out.put("view_title", view.title());
        out.put("columns", DashboardModel.columnsJson(cols));
        out.put("lanes", lanesJson);
        return out;
    }

    /** One line per branch job of the lane, most recently run first. */
    @NonNull
    static JSONArray branches(@NonNull List<StatsStore.RunRow> laneRuns) {
        Map<String, List<StatsStore.RunRow>> byJob = new HashMap<>();
        for (StatsStore.RunRow r : laneRuns) {
            byJob.computeIfAbsent(r.job(), k -> new ArrayList<>()).add(r);
        }
        List<List<StatsStore.RunRow>> groups = new ArrayList<>(byJob.values());
        groups.forEach(g -> g.sort(Comparator.comparingLong(StatsStore.RunRow::startedMs)));
        groups.sort(Comparator.comparingLong(
                        (List<StatsStore.RunRow> g) -> g.get(g.size() - 1).startedMs())
                .reversed());
        JSONArray out = new JSONArray();
        for (List<StatsStore.RunRow> g : groups) {
            DashboardModel.Acc acc = new DashboardModel.Acc();
            g.forEach(acc::add);
            StatsStore.RunRow last = g.get(g.size() - 1);
            JSONObject o = acc.json(null);
            o.put("job", last.job());
            o.put("branch", last.branch() == null ? JSONNull.getInstance() : last.branch());
            o.put("last_number", last.number());
            o.put("last_result", last.result());
            o.put("last_started_ms", last.startedMs());
            out.add(o);
        }
        return out;
    }

    /** Per stage name: cells over the schedule. Stages in their usual order in the lane's runs. */
    @NonNull
    static JSONArray stageTrends(
            @NonNull List<StatsStore.RunRow> laneRuns,
            @NonNull Map<String, List<StatsStore.StageRow>> stagesByRun,
            @NonNull List<DashboardModel.Column> cols,
            @NonNull String[] laneStates) {
        // stage name -> pseudo runs (one per execution), and its mean position for the order
        Map<String, List<StatsStore.RunRow>> byStage = new HashMap<>();
        Map<String, double[]> position = new HashMap<>(); // {sum of idx, count}
        for (StatsStore.RunRow r : laneRuns) {
            for (StatsStore.StageRow s : stagesByRun.getOrDefault(r.job() + "#" + r.number(), List.of())) {
                double[] p = position.computeIfAbsent(s.name(), k -> new double[2]);
                p[0] += s.idx();
                p[1]++;
                String result = stageResult(s.status());
                if (result == null) {
                    continue;
                }
                byStage.computeIfAbsent(s.name(), k -> new ArrayList<>())
                        .add(new StatsStore.RunRow(
                                r.job(),
                                r.number(),
                                r.project(),
                                r.branch(),
                                r.pr(),
                                null,
                                r.startedMs(), // the run's period, so stage and run cells line up
                                s.durationMs(),
                                result));
            }
        }
        List<String> names = new ArrayList<>(position.keySet());
        names.sort(Comparator.comparingDouble((String n) -> position.get(n)[0] / position.get(n)[1])
                .thenComparing(Comparator.naturalOrder()));
        JSONArray out = new JSONArray();
        for (String name : names) {
            List<StatsStore.RunRow> execs = byStage.getOrDefault(name, List.of());
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("cells", DashboardModel.cellsJson(DashboardModel.cells(execs, cols), laneStates));
            out.add(o);
        }
        return out;
    }

    /** The lane's runs in the window, newest first, each with its stages in order. */
    @NonNull
    static JSONArray runList(
            @NonNull List<StatsStore.RunRow> laneRuns,
            @NonNull Map<String, List<StatsStore.StageRow>> stagesByRun,
            long windowStart) {
        List<StatsStore.RunRow> sorted = new ArrayList<>();
        for (StatsStore.RunRow r : laneRuns) {
            if (r.startedMs() >= windowStart) {
                sorted.add(r);
            }
        }
        sorted.sort(Comparator.comparingLong(StatsStore.RunRow::startedMs).reversed());
        JSONArray out = new JSONArray();
        for (StatsStore.RunRow r : sorted.subList(0, Math.min(MAX_RUNS, sorted.size()))) {
            JSONObject o = new JSONObject();
            o.put("job", r.job());
            o.put("branch", r.branch() == null ? JSONNull.getInstance() : r.branch());
            o.put("number", r.number());
            o.put("result", r.result());
            o.put("started_ms", r.startedMs());
            o.put("duration_ms", r.durationMs());
            JSONArray st = new JSONArray();
            List<StatsStore.StageRow> rs =
                    new ArrayList<>(stagesByRun.getOrDefault(r.job() + "#" + r.number(), List.of()));
            rs.sort(Comparator.comparingInt(StatsStore.StageRow::idx));
            for (StatsStore.StageRow s : rs) {
                JSONObject so = new JSONObject();
                so.put("name", s.name());
                so.put("status", s.status());
                so.put("duration_ms", s.durationMs());
                st.add(so);
            }
            o.put("stages", st);
            out.add(o);
        }
        return out;
    }
}
