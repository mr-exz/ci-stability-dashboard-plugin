package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * Computes everything the overview page shows from the stored runs; {@code /stats.json} is this model as is,
 * so the page and the JSON cannot differ. The pieces (schedule, coverage, cells) are shared with
 * {@link JobModel}.
 *
 * <p>Generalized to any {@link Section}:
 *
 * <ul>
 *   <li><b>One column schedule for every table</b>: older times one column per ISO week (Monday 00:00 UTC,
 *       computed on the epoch), then one column per day from the Monday of the week holding today-7 up to
 *       today — no day lost or counted twice, no future day.
 *   <li><b>Honest coverage</b> per cell: {@code null} (unknown) for a period before the oldest stored run of the
 *       lane, or before the oldest stored run of a job whose run #1 is not stored; {@code partial} for the
 *       period holding that oldest run or touched by a hole in the stored run numbers (runs discarded unseen);
 *       else {@code complete}. A 0 is a real zero.
 *   <li><b>Durations over SUCCESS runs only</b> ("time to pass"), always with their {@code n}: mean (rounded
 *       half up), median (mean of the middle pair), p90 (nearest rank).
 * </ul>
 *
 * <p>Also: success rate ({@code SUCCESS / (SUCCESS+UNSTABLE+FAILURE)}; aborted and not-built runs
 * are neither), and flakiness: a revision of a job that failed (or was unstable) and later passed on a rerun
 * of the same revision, counted once, in the period of the passing run.
 */
final class DashboardModel {

    static final long DAY = 86_400_000L;
    static final long WEEK = 7 * DAY;
    /** 1970-01-05 was a Monday. */
    static final long MONDAY_OFFSET = 4 * DAY;

    /**
     * The time axis of every chart and table: one unit per chart, so neighbouring points compare (a week next to
     * a day would look like a jump). {@code stats.json?schedule=days|weeks}.
     */
    enum Schedule {
        // The periods of every page (overview, pull requests, job page): the only place they are defined. The
        // pages get them, with labels and the KPI window, as "period" in their JSON (periodJson).
        /** This week (from Monday, UTC): daily columns. */
        THIS_WEEK("week", 0, 0, "This week", "the week before"),
        /** This month (from the 1st, UTC): daily columns. */
        THIS_MONTH("month", 0, 0, "This month", "the month before"),
        LAST_7("7d", 7, 7, "7 days", "the 7 days before"),
        LAST_14("14d", 14, 14, "2 weeks", "the 2 weeks before"),
        LAST_30("30d", 30, 30, "30 days", "the 30 days before"),
        /** Weekly columns from here on. */
        LAST_90("90d", 13, 90, "3 months", "the 3 months before"),
        LAST_180("180d", 26, 180, "6 months", "the 6 months before"),
        LAST_365("365d", 52, 365, "1 year", "the year before"),
        /** Tests only (not offered on the pages): weeks, then the days from the Monday of a week ago. */
        MIXED("mixed", 13, 7, null, "the 7 days before");

        /** When a request names no period, or an unknown one. */
        static final Schedule DEFAULT = LAST_7;

        final String key;
        final int count;
        final int windowDays;

        @CheckForNull
        final String label;

        final String before;

        Schedule(String key, int count, int windowDays, @CheckForNull String label, String before) {
            this.key = key;
            this.count = count;
            this.windowDays = windowDays;
            this.label = label;
            this.before = before;
        }

        /**
         * For the pages: this period ({@code key}, {@code label}, {@code before}, its KPI window {@code from},
         * {@code to}, {@code prev_from}, {@code prev_to}) and the periods to choose from ({@code options}).
         */
        @NonNull
        JSONObject json(long nowMs) {
            Window w = window(nowMs);
            JSONObject o = new JSONObject();
            o.put("key", key);
            o.put("label", label == null ? key : label);
            o.put("before", before);
            o.put("from", w.from());
            o.put("to", w.to());
            o.put("prev_from", w.prevFrom());
            o.put("prev_to", w.prevTo());
            JSONArray options = new JSONArray();
            for (Schedule s : values()) {
                if (s.label != null) {
                    JSONObject x = new JSONObject();
                    x.put("key", s.key);
                    x.put("label", s.label);
                    options.add(x);
                }
            }
            o.put("options", options);
            return o;
        }

        /** The KPI window: {@code [from, to)} and the period before it, {@code [prevFrom, prevTo)}. */
        @NonNull
        Window window(long nowMs) {
            return switch (this) {
                case THIS_WEEK -> {
                    long from = monday(nowMs);
                    yield new Window(from, nowMs + 1, from - WEEK, from);
                }
                case THIS_MONTH -> {
                    long from = monthStart(nowMs);
                    yield new Window(from, nowMs + 1, monthStart(from - 1), from);
                }
                default -> {
                    long len = windowDays * DAY;
                    yield new Window(nowMs - len, nowMs + 1, nowMs - 2 * len, nowMs - len);
                }
            };
        }

        @NonNull
        List<Column> columns(long nowMs) {
            List<Column> cols = new ArrayList<>();
            switch (this) {
                case THIS_WEEK, THIS_MONTH -> {
                    long today = dayStart(nowMs);
                    for (long d = window(nowMs).from(); d <= today; d += DAY) {
                        cols.add(new Column(d, d + DAY, true));
                    }
                }
                case LAST_7, LAST_14, LAST_30 -> {
                    long today = dayStart(nowMs);
                    for (long d = today - DAY * (count - 1); d <= today; d += DAY) {
                        cols.add(new Column(d, d + DAY, true));
                    }
                }
                case LAST_90, LAST_180, LAST_365 -> {
                    long week = monday(nowMs);
                    for (long w = week - WEEK * (count - 1); w <= week; w += WEEK) {
                        cols.add(new Column(w, w + WEEK, false));
                    }
                }
                default -> cols.addAll(DashboardModel.columns(nowMs, count));
            }
            return cols;
        }

        /** The period a request names; {@link #DEFAULT} when it names none (or an unknown one). */
        @NonNull
        static Schedule of(@CheckForNull String key) {
            for (Schedule s : values()) {
                if (s.key.equals(key)) {
                    return s;
                }
            }
            return DEFAULT;
        }
    }

    private DashboardModel() {}

    static long monday(long ms) {
        return ms - Math.floorMod(ms - MONDAY_OFFSET, WEEK);
    }

    /** The KPI window of a period and the one before it. */
    record Window(long from, long to, long prevFrom, long prevTo) {}

    /** The 1st of the month of {@code ms}, 00:00 UTC. */
    static long monthStart(long ms) {
        java.time.LocalDate d = java.time.Instant.ofEpochMilli(ms)
                .atZone(java.time.ZoneOffset.UTC)
                .toLocalDate();
        return d.withDayOfMonth(1)
                .atStartOfDay(java.time.ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli();
    }

    static long dayStart(long ms) {
        return ms - Math.floorMod(ms, DAY);
    }

    record Column(long startMs, long endMs, boolean daily) {
        boolean contains(long ms) {
            return ms >= startMs && ms < endMs;
        }
    }

    /** The shared schedule: weekly columns, then daily columns ending today. */
    @NonNull
    static List<Column> columns(long nowMs, int windowWeeks) {
        List<Column> cols = new ArrayList<>();
        long firstWeek = monday(nowMs) - WEEK * (windowWeeks - 1);
        long today = dayStart(nowMs);
        long dailyStart = monday(today - 7 * DAY);
        for (long w = firstWeek; w < dailyStart; w += WEEK) {
            cols.add(new Column(w, w + WEEK, false));
        }
        for (long d = dailyStart; d <= today; d += DAY) {
            cols.add(new Column(d, d + DAY, true));
        }
        return cols;
    }

    static int columnOf(@NonNull List<Column> cols, long ms) {
        for (int i = 0; i < cols.size(); i++) {
            if (cols.get(i).contains(ms)) {
                return i;
            }
        }
        return -1;
    }

    @NonNull
    static JSONArray columnsJson(@NonNull List<Column> cols) {
        JSONArray out = new JSONArray();
        for (Column c : cols) {
            JSONObject o = new JSONObject();
            o.put(
                    "start",
                    Instant.ofEpochMilli(c.startMs())
                            .atZone(ZoneOffset.UTC)
                            .toLocalDate()
                            .toString());
            o.put("start_ms", c.startMs());
            o.put("daily", c.daily());
            out.add(o);
        }
        return out;
    }

    /** Accumulates the runs of one cell (or one KPI window). */
    static final class Acc {
        int runs;
        int ok;
        int failed;
        int unstable;
        int aborted;
        int flaky;
        boolean revisions;
        final List<Long> durations = new ArrayList<>();

        void add(@NonNull StatsStore.RunRow r) {
            runs++;
            switch (r.result()) {
                case "SUCCESS" -> {
                    ok++;
                    durations.add(r.durationMs());
                }
                case "FAILURE" -> failed++;
                case "UNSTABLE" -> unstable++;
                default -> aborted++; // ABORTED, NOT_BUILT
            }
            if (r.revision() != null) {
                revisions = true;
            }
        }

        void merge(@NonNull Acc o) {
            runs += o.runs;
            ok += o.ok;
            failed += o.failed;
            unstable += o.unstable;
            aborted += o.aborted;
            flaky += o.flaky;
            revisions |= o.revisions;
            durations.addAll(o.durations);
        }

        @NonNull
        JSONObject json(@CheckForNull String state) {
            JSONObject o = new JSONObject();
            if (state != null) {
                o.put("state", state);
            }
            o.put("runs", runs);
            o.put("ok", ok);
            o.put("failed", failed);
            o.put("unstable", unstable);
            o.put("aborted", aborted);
            int decided = ok + failed + unstable;
            o.put("rate", decided == 0 ? JSONNull.getInstance() : (Object) ((double) ok / decided));
            List<Long> s = new ArrayList<>(durations);
            s.sort(Comparator.naturalOrder());
            int n = s.size();
            o.put("n", n);
            o.put("mean", n == 0 ? JSONNull.getInstance() : (Object) mean(s));
            o.put("median", n == 0 ? JSONNull.getInstance() : (Object) median(s));
            o.put("p90", n == 0 ? JSONNull.getInstance() : (Object) p90(s));
            // no revision recorded (plain jobs, stages): flakiness is unknown, not 0
            o.put("flaky", revisions ? (Object) flaky : JSONNull.getInstance());
            return o;
        }
    }

    static long mean(@NonNull List<Long> sorted) {
        long sum = 0;
        for (long d : sorted) {
            sum += d;
        }
        return (sum + sorted.size() / 2) / sorted.size();
    }

    static long median(@NonNull List<Long> sorted) {
        int m = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(m) : (sorted.get(m - 1) + sorted.get(m)) / 2;
    }

    static long p90(@NonNull List<Long> sorted) {
        return percentile(sorted, 90);
    }

    /** The nearest-rank percentile of a sorted, non-empty list: the smallest value with {@code pct}% at or below. */
    static long percentile(@NonNull List<Long> sorted, int pct) {
        int rank = (int) Math.ceil(pct / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /** Coverage state per column of the runs of one job: "unknown", "partial" or "complete". */
    @NonNull
    static String[] coverage(@NonNull List<StatsStore.RunRow> jobRuns, @NonNull List<Column> cols) {
        String[] state = new String[cols.size()];
        if (jobRuns.isEmpty()) {
            Arrays.fill(state, "unknown");
            return state;
        }
        List<StatsStore.RunRow> byNumber = new ArrayList<>(jobRuns);
        byNumber.sort(Comparator.comparingInt(StatsStore.RunRow::number));
        boolean sinceCreation = byNumber.get(0).number() == 1;
        long oldestMs =
                byNumber.stream().mapToLong(StatsStore.RunRow::startedMs).min().orElseThrow();
        boolean[] gap = new boolean[cols.size()];
        for (int i = 1; i < byNumber.size(); i++) {
            StatsStore.RunRow a = byNumber.get(i - 1);
            StatsStore.RunRow b = byNumber.get(i);
            if (b.number() - a.number() > 1) {
                long lo = Math.min(a.startedMs(), b.startedMs());
                long hi = Math.max(a.startedMs(), b.startedMs());
                for (int c = 0; c < cols.size(); c++) {
                    if (cols.get(c).startMs() <= hi && cols.get(c).endMs() > lo) {
                        gap[c] = true;
                    }
                }
            }
        }
        for (int c = 0; c < cols.size(); c++) {
            Column col = cols.get(c);
            if (!sinceCreation && col.endMs() <= oldestMs) {
                state[c] = "unknown";
            } else if ((!sinceCreation && col.contains(oldestMs)) || gap[c]) {
                state[c] = "partial";
            } else {
                state[c] = "complete";
            }
        }
        return state;
    }

    /** Several jobs feeding one lane: unknown only when unknown for all, complete only when complete for all. */
    @NonNull
    static String combine(@NonNull List<String> states) {
        if (states.isEmpty() || states.stream().allMatch("unknown"::equals)) {
            return "unknown";
        }
        return states.stream().allMatch("complete"::equals) ? "complete" : "partial";
    }

    /**
     * Coverage of a lane: per job (branch), combined; and unknown before the oldest stored run of the lane —
     * branch and PR jobs are deleted with their runs, so a period before what the lane recorded is not known.
     */
    @NonNull
    static String[] laneCoverage(@NonNull List<StatsStore.RunRow> laneRuns, @NonNull List<Column> cols) {
        String[] out = new String[cols.size()];
        if (laneRuns.isEmpty()) {
            Arrays.fill(out, "unknown");
            return out;
        }
        Map<String, List<StatsStore.RunRow>> byJob = new TreeMap<>();
        for (StatsStore.RunRow r : laneRuns) {
            byJob.computeIfAbsent(r.job(), k -> new ArrayList<>()).add(r);
        }
        List<String[]> perJob = new ArrayList<>();
        byJob.values().forEach(rs -> perJob.add(coverage(rs, cols)));
        long oldest =
                laneRuns.stream().mapToLong(StatsStore.RunRow::startedMs).min().orElseThrow();
        for (int c = 0; c < cols.size(); c++) {
            if (cols.get(c).endMs() <= oldest) {
                out[c] = "unknown";
                continue;
            }
            List<String> states = new ArrayList<>();
            for (String[] s : perJob) {
                states.add(s[c]);
            }
            out[c] = combine(states);
        }
        return out;
    }

    /** Per-column accumulators of one lane's runs, flakiness included. */
    @NonNull
    static Acc[] cells(@NonNull List<StatsStore.RunRow> laneRuns, @NonNull List<Column> cols) {
        Acc[] accs = new Acc[cols.size()];
        for (int c = 0; c < accs.length; c++) {
            accs[c] = new Acc();
        }
        for (StatsStore.RunRow r : laneRuns) {
            int c = columnOf(cols, r.startedMs());
            if (c >= 0) {
                accs[c].add(r);
            }
        }
        for (long passMs : flakyPasses(laneRuns)) {
            int c = columnOf(cols, passMs);
            if (c >= 0) {
                accs[c].flaky++;
            }
        }
        return accs;
    }

    /** Cells as JSON: {@code null} where the state is unknown. */
    @NonNull
    static JSONArray cellsJson(@NonNull Acc[] accs, @NonNull String[] states) {
        JSONArray out = new JSONArray();
        for (int c = 0; c < accs.length; c++) {
            out.add("unknown".equals(states[c]) ? JSONNull.getInstance() : accs[c].json(states[c]));
        }
        return out;
    }

    /**
     * Start times of the passing runs that make a revision flaky: per (job, revision), the first SUCCESS after a
     * FAILURE or UNSTABLE of the same revision. Once per revision.
     */
    @NonNull
    static List<Long> flakyPasses(@NonNull List<StatsStore.RunRow> laneRuns) {
        Map<String, List<StatsStore.RunRow>> byRevision = new HashMap<>();
        for (StatsStore.RunRow r : laneRuns) {
            if (r.revision() != null) {
                byRevision
                        .computeIfAbsent(r.job() + "\n" + r.revision(), k -> new ArrayList<>())
                        .add(r);
            }
        }
        List<Long> out = new ArrayList<>();
        for (List<StatsStore.RunRow> rs : byRevision.values()) {
            rs.sort(Comparator.comparingInt(StatsStore.RunRow::number));
            boolean failed = false;
            for (StatsStore.RunRow r : rs) {
                if ("FAILURE".equals(r.result()) || "UNSTABLE".equals(r.result())) {
                    failed = true;
                } else if (failed && "SUCCESS".equals(r.result())) {
                    out.add(r.startedMs());
                    break;
                }
            }
        }
        return out;
    }

    @NonNull
    static Acc window(@NonNull List<StatsStore.RunRow> laneRuns, long fromMs, long toMs) {
        Acc acc = new Acc();
        for (StatsStore.RunRow r : laneRuns) {
            if (r.startedMs() >= fromMs && r.startedMs() < toMs) {
                acc.add(r);
            }
        }
        for (long passMs : flakyPasses(laneRuns)) {
            if (passMs >= fromMs && passMs < toMs) {
                acc.flaky++;
            }
        }
        return acc;
    }

    /** KPI tiles: the schedule's period against the one before. */
    @NonNull
    static JSONObject kpi(@NonNull List<StatsStore.RunRow> laneRuns, long nowMs, @NonNull Schedule schedule) {
        Window w = schedule.window(nowMs);
        JSONObject k = new JSONObject();
        k.put("current", window(laneRuns, w.from(), w.to()).json(null));
        k.put("previous", window(laneRuns, w.prevFrom(), w.prevTo()).json(null));
        return k;
    }

    /** The lanes of a view that hold runs, in rule order ({@link Section#ALL} first). */
    @NonNull
    static List<Section.Lane> lanesPresent(@NonNull Section s, @NonNull Set<String> keys) {
        List<Section.Lane> out = new ArrayList<>();
        if (keys.contains(Section.ALL.key())) {
            out.add(Section.ALL);
        }
        for (Section.Lane l : s.lanes()) {
            if (keys.contains(l.key())) {
                out.add(l);
            }
        }
        return out;
    }

    @NonNull
    static JSONObject laneJson(@NonNull Section.Lane lane) {
        JSONObject o = new JSONObject();
        o.put("key", lane.key());
        o.put("name", lane.name());
        return o;
    }

    /** The runs of one row, per lane key; and the project(s) behind the row. */
    private static final class RowData {
        final Map<String, List<StatsStore.RunRow>> lanes = new LinkedHashMap<>();
        final Set<String> projects = new java.util.TreeSet<>();
    }

    @NonNull
    static JSONObject compute(
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<Section> sections,
            long nowMs,
            @NonNull Schedule schedule) {
        List<Column> cols = schedule.columns(nowMs);

        // view id -> row label -> runs per lane key
        Map<String, Map<String, RowData>> byView = new HashMap<>();
        for (StatsStore.RunRow r : runs) {
            Section.Match m = Section.match(sections, r.project(), r.branch(), r.pr());
            if (m == null) {
                continue; // a run of a job (or branch) no view tracks (any more)
            }
            RowData rd = byView.computeIfAbsent(m.section().id(), k -> new TreeMap<>())
                    .computeIfAbsent(m.row(), k -> new RowData());
            rd.projects.add(r.project());
            rd.lanes.computeIfAbsent(m.lane().key(), k -> new ArrayList<>()).add(r);
        }

        JSONArray sectionsJson = new JSONArray();
        for (Section s : sections) {
            Map<String, RowData> rows = byView.getOrDefault(s.id(), Map.of());
            Set<String> keys = new java.util.HashSet<>();
            rows.values().forEach(rd -> keys.addAll(rd.lanes.keySet()));
            List<Section.Lane> lanes = lanesPresent(s, keys);

            Map<String, List<Acc>[]> laneAccs = new HashMap<>();
            Map<String, List<String>[]> laneStates = new HashMap<>();
            for (Section.Lane lane : lanes) {
                @SuppressWarnings("unchecked")
                List<Acc>[] accs = new List[cols.size()];
                @SuppressWarnings("unchecked")
                List<String>[] states = new List[cols.size()];
                for (int c = 0; c < cols.size(); c++) {
                    accs[c] = new ArrayList<>();
                    states[c] = new ArrayList<>();
                }
                laneAccs.put(lane.key(), accs);
                laneStates.put(lane.key(), states);
            }

            JSONArray rowsJson = new JSONArray();
            for (Map.Entry<String, RowData> e : rows.entrySet()) {
                JSONObject rowJson = new JSONObject();
                rowJson.put("label", e.getKey());
                rowJson.put("project", e.getValue().projects.iterator().next());
                for (Section.Lane lane : lanes) {
                    List<StatsStore.RunRow> laneRuns = e.getValue().lanes.getOrDefault(lane.key(), List.of());
                    Acc[] accs = cells(laneRuns, cols);
                    String[] states = laneCoverage(laneRuns, cols);
                    for (int c = 0; c < cols.size(); c++) {
                        laneStates.get(lane.key())[c].add(states[c]);
                        if (!"unknown".equals(states[c])) {
                            laneAccs.get(lane.key())[c].add(accs[c]);
                        }
                    }
                    rowJson.put(lane.key(), cellsJson(accs, states));
                }
                rowsJson.add(rowJson);
            }

            JSONObject total = new JSONObject();
            JSONObject kpis = new JSONObject();
            for (Section.Lane lane : lanes) {
                JSONArray cells = new JSONArray();
                for (int c = 0; c < cols.size(); c++) {
                    String state = combine(laneStates.get(lane.key())[c]);
                    if ("unknown".equals(state)) {
                        cells.add(JSONNull.getInstance());
                    } else {
                        Acc sum = new Acc();
                        laneAccs.get(lane.key())[c].forEach(sum::merge);
                        cells.add(sum.json(state));
                    }
                }
                total.put(lane.key(), cells);
                List<StatsStore.RunRow> laneRuns = new ArrayList<>();
                rows.values().forEach(rd -> laneRuns.addAll(rd.lanes.getOrDefault(lane.key(), List.of())));
                kpis.put(lane.key(), kpi(laneRuns, nowMs, schedule));
            }

            JSONObject sj = new JSONObject();
            sj.put("id", s.id());
            sj.put("title", s.title());
            sj.put("jobs", s.jobs().pattern());
            JSONArray lanesJson = new JSONArray();
            lanes.forEach(l -> lanesJson.add(laneJson(l)));
            sj.put("lanes", lanesJson);
            sj.put("rows", rowsJson);
            sj.put("total", total);
            sj.put("kpi", kpis);
            sectionsJson.add(sj);
        }

        JSONObject out = new JSONObject();
        out.put("generated_ms", nowMs);
        out.put("schedule", schedule.key);
        out.put("period", schedule.json(nowMs));
        out.put("columns", columnsJson(cols));
        out.put("sections", sectionsJson);
        return out;
    }
}
