package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.alert.DurationRule;
import io.github.mrexz.cistability.alert.FlakyRule;
import io.github.mrexz.cistability.alert.RateRule;
import io.github.mrexz.cistability.alert.StreakRule;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates the alert rules over the stored runs. Pure: no Jenkins, no store; {@link AlertService} keeps the
 * state and sends the notifications on changes.
 *
 * <p>A subject is a (project, lane) — or a (branch job) for the red streak. A subject without enough data for a
 * rule (too few runs in the windows) gives no finding: its state stays as it was.
 */
final class AlertEngine {

    static final long WINDOW = 7 * DashboardModel.DAY;

    private AlertEngine() {}

    enum Level {
        OK,
        WARNING,
        CRITICAL
    }

    /** Which rules run, on which lanes, with which thresholds: one per view. */
    record Settings(
            @NonNull Set<String> lanes,
            @NonNull StreakRule streak,
            @NonNull RateRule rate,
            @NonNull DurationRule duration,
            @NonNull FlakyRule flaky) {

        static Settings of(@NonNull io.github.mrexz.cistability.config.AlertsConfig a) {
            return new Settings(
                    a.laneKeys(), a.getRedStreak(), a.getSuccessRate(), a.getDurationRegression(), a.getFlakiness());
        }

        /** Every rule on, default thresholds, lanes main / release / all. */
        static Settings defaults() {
            return of(new io.github.mrexz.cistability.config.AlertsConfig());
        }

        boolean enabled(@NonNull String rule) {
            return switch (rule) {
                case "streak" -> streak.isEnabled();
                case "rate" -> rate.isEnabled();
                case "duration" -> duration.isEnabled();
                case "flaky" -> flaky.isEnabled();
                default -> false;
            };
        }
    }

    /**
     * One evaluated subject.
     *
     * @param key stable identity of the alert: rule + subject
     * @param value the measured value, readable ("3 failed in a row", "86.4%")
     * @param detail context ("last: master #412 FAILURE", "threshold < 90%")
     */
    record Finding(
            @NonNull String key,
            @NonNull String rule,
            @NonNull String project,
            @NonNull String view,
            @NonNull String row,
            @NonNull String lane,
            @NonNull String laneName,
            @CheckForNull String job,
            @NonNull Level level,
            @NonNull String value,
            @NonNull String detail) {}

    static String ruleTitle(@NonNull String rule) {
        return switch (rule) {
            case "streak" -> "Red streak";
            case "rate" -> "Success rate";
            case "duration" -> "Duration regression";
            case "flaky" -> "Flakiness";
            default -> rule;
        };
    }

    private record LaneKey(String project, String view, String row, String lane, String laneName) {}

    @NonNull
    static List<Finding> evaluate(@NonNull List<StatsStore.RunRow> runs, @NonNull List<Section> sections, long nowMs) {
        Map<LaneKey, List<StatsStore.RunRow>> byLane = new LinkedHashMap<>();
        Map<LaneKey, Settings> settings = new LinkedHashMap<>();
        for (StatsStore.RunRow r : runs) {
            Section.Match m = Section.match(sections, r.project(), r.branch(), r.pr());
            if (m == null || !m.section().alerts().lanes().contains(m.lane().key())) {
                continue;
            }
            byLane.computeIfAbsent(
                            new LaneKey(
                                    r.project(),
                                    m.section().title(),
                                    m.row(),
                                    m.lane().key(),
                                    m.lane().name()),
                            k -> new ArrayList<>())
                    .add(r);
            settings.putIfAbsent(
                    new LaneKey(
                            r.project(),
                            m.section().title(),
                            m.row(),
                            m.lane().key(),
                            m.lane().name()),
                    m.section().alerts());
        }
        List<Finding> out = new ArrayList<>();
        for (Map.Entry<LaneKey, List<StatsStore.RunRow>> e : byLane.entrySet()) {
            LaneKey k = e.getKey();
            List<StatsStore.RunRow> lr = e.getValue();
            Settings s = settings.get(k);
            if (s.streak().isEnabled()) {
                streaks(k, lr, s.streak(), out);
            }
            if (s.rate().isEnabled()) {
                rate(k, lr, s.rate(), nowMs, out);
            }
            if (s.duration().isEnabled()) {
                duration(k, lr, s.duration(), nowMs, out);
            }
            if (s.flaky().isEnabled()) {
                flaky(k, lr, s.flaky(), nowMs, out);
            }
        }
        return out;
    }

    private static Finding finding(
            LaneKey k, String rule, @CheckForNull String job, Level level, String value, String detail) {
        String key = rule + "|" + k.project() + "|" + k.lane() + (job == null ? "" : "|" + job);
        return new Finding(
                key, rule, k.project(), k.view(), k.row(), k.lane(), k.laneName(), job, level, value, detail);
    }

    /** Per branch job: failed/unstable runs in a row, newest first; aborted runs are skipped. */
    private static void streaks(LaneKey k, List<StatsStore.RunRow> lr, StreakRule rule, List<Finding> out) {
        Map<String, List<StatsStore.RunRow>> byJob = new LinkedHashMap<>();
        for (StatsStore.RunRow r : lr) {
            byJob.computeIfAbsent(r.job(), x -> new ArrayList<>()).add(r);
        }
        for (List<StatsStore.RunRow> jr : byJob.values()) {
            jr.sort(Comparator.comparingInt(StatsStore.RunRow::number).reversed());
            int streak = 0;
            StatsStore.RunRow newest = null;
            for (StatsStore.RunRow r : jr) {
                if ("FAILURE".equals(r.result()) || "UNSTABLE".equals(r.result())) {
                    streak++;
                    if (newest == null) {
                        newest = r;
                    }
                } else if ("SUCCESS".equals(r.result())) {
                    break;
                }
            }
            StatsStore.RunRow last = jr.get(0);
            Level level = streak >= rule.getCritical()
                    ? Level.CRITICAL
                    : streak >= rule.getWarning() ? Level.WARNING : Level.OK;
            String where = last.branch() == null ? "" : last.branch() + " ";
            out.add(finding(
                    k,
                    "streak",
                    last.job(),
                    level,
                    streak + " failed in a row",
                    "last: " + where + "#" + last.number() + " " + last.result()));
        }
    }

    private static void rate(LaneKey k, List<StatsStore.RunRow> lr, RateRule rule, long now, List<Finding> out) {
        DashboardModel.Acc acc = DashboardModel.window(lr, now - WINDOW, now + 1);
        int decided = acc.ok + acc.failed + acc.unstable;
        if (decided < Math.max(1, rule.getMinRuns())) {
            return; // too few runs to judge
        }
        double pct = 100.0 * acc.ok / decided;
        Level level = pct < rule.getCriticalPercent()
                ? Level.CRITICAL
                : pct < rule.getWarningPercent() ? Level.WARNING : Level.OK;
        out.add(finding(
                k,
                "rate",
                null,
                level,
                String.format(Locale.ROOT, "%.1f%%", pct),
                acc.ok + " of " + decided + " runs passed in 7 days (warning below " + rule.getWarningPercent()
                        + "%, critical below " + rule.getCriticalPercent() + "%)"));
    }

    private static void duration(
            LaneKey k, List<StatsStore.RunRow> lr, DurationRule rule, long now, List<Finding> out) {
        List<Long> cur = successDurations(lr, now - WINDOW, now + 1);
        List<Long> prev = successDurations(lr, now - 2 * WINDOW, now - WINDOW);
        int min = Math.max(1, rule.getMinRuns());
        if (cur.size() < min || prev.size() < min) {
            return;
        }
        boolean p90 = "p90".equals(rule.getStatistic());
        long c = p90 ? DashboardModel.p90(cur) : DashboardModel.median(cur);
        long p = p90 ? DashboardModel.p90(prev) : DashboardModel.median(prev);
        if (p <= 0) {
            return;
        }
        double increase = 100.0 * (c - p) / p;
        Level level = increase >= rule.getCriticalPercent()
                ? Level.CRITICAL
                : increase >= rule.getWarningPercent() ? Level.WARNING : Level.OK;
        String stat = p90 ? "p90" : "median";
        out.add(finding(
                k,
                "duration",
                null,
                level,
                String.format(Locale.ROOT, "%+.0f%%", increase),
                stat + " " + minutes(c) + " in the last 7 days vs " + minutes(p) + " the 7 before (n=" + cur.size()
                        + "/" + prev.size() + ")"));
    }

    private static void flaky(LaneKey k, List<StatsStore.RunRow> lr, FlakyRule rule, long now, List<Finding> out) {
        if (lr.stream().noneMatch(r -> r.revision() != null)) {
            return; // no revisions recorded (plain jobs): flakiness is unknown
        }
        long n = DashboardModel.flakyPasses(lr).stream()
                .filter(t -> t >= now - WINDOW && t <= now)
                .count();
        Level level = n >= rule.getCritical() ? Level.CRITICAL : n >= rule.getWarning() ? Level.WARNING : Level.OK;
        out.add(finding(
                k,
                "flaky",
                null,
                level,
                n + " flaky revisions",
                "revisions that failed and passed on a rerun, last 7 days"));
    }

    private static List<Long> successDurations(List<StatsStore.RunRow> lr, long from, long to) {
        List<Long> out = new ArrayList<>();
        for (StatsStore.RunRow r : lr) {
            if ("SUCCESS".equals(r.result()) && r.startedMs() >= from && r.startedMs() < to) {
                out.add(r.durationMs());
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static String minutes(long ms) {
        long s = Math.round(ms / 1000.0);
        return s < 60 ? s + "s" : (s / 60) + "m " + String.format(Locale.ROOT, "%02d", s % 60) + "s";
    }
}
