package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * Features of a delivery flow: one per pull request into a first-step project (e.g. a component repository),
 * followed from its task to the flow's last step.
 *
 * <p>Phases of a feature:
 *
 * <ol>
 *   <li><b>Backlog</b>: the task (Jira issue) was created → its first commit;
 *   <li><b>Coding</b>: first commit → pull request opened;
 *   <li><b>Review</b>: opened → merged;
 *   <li>then one phase per flow step: for the first step, merged → the end of the first branch run that built the
 *       merge commit (queue and build); for the next ones, the chain's wait and run of that step.
 * </ol>
 *
 * <p>Lead time is from the first commit (the pull request's opening when no commit time is known) to the last
 * step's successful end; task lead time is from the task's creation. A phase still going on is open-ended at now.
 */
final class FeatureModel {

    /** Features sent to the page: the newest ones of the last {@link #HISTORY}. */
    static final int MAX_ITEMS = 3000;

    /** How far back features are listed; the page filters them by period (this week ... a year). */
    static final long HISTORY = 366 * DashboardModel.DAY;

    static final List<String> PRE_PHASES = List.of("Backlog", "Coding", "Review");

    private FeatureModel() {}

    /** Everything the features of the flows are built from. */
    record Data(
            @NonNull List<StatsStore.PullRequestRow> pullRequests,
            @NonNull Map<String, StatsStore.IssueRow> issues,
            @NonNull List<StatsStore.CommitRow> commits,
            boolean jira) {}

    /** One phase: its time, and whether it is still going on. */
    record Phase(long ms, boolean running) {}

    /** A feature: a pull request with its issues, the chain of its merge, its phases. */
    record Feature(
            @NonNull String row,
            @NonNull StatsStore.PullRequestRow pr,
            @NonNull List<StatsStore.IssueRow> issues,
            @CheckForNull FlowModel.Chain chain,
            @NonNull String status,
            @NonNull List<Phase> phases, // null entries: not reached / unknown
            @CheckForNull Long taskCreatedMs,
            @CheckForNull Long leadMs,
            @CheckForNull Long taskLeadMs) {

        long startMs() {
            Long first = pr.firstCommitMs();
            return first != null && first < pr.createdMs() ? first : pr.createdMs();
        }

        /** Merged or last updated: what orders the list. */
        long activityMs() {
            Long closed = pr.closedMs();
            return closed != null ? closed : pr.updatedMs();
        }

        boolean merged() {
            return "MERGED".equals(pr.state());
        }

        @CheckForNull
        Long reviewMs() {
            Long closed = pr.closedMs();
            return merged() && closed != null ? closed - pr.createdMs() : null;
        }

        @CheckForNull
        Long codingMs() {
            Long first = pr.firstCommitMs();
            return first == null ? null : Math.max(0, pr.createdMs() - first);
        }

        /** First commit → merged. */
        @CheckForNull
        Long branchLifeMs() {
            Long closed = pr.closedMs();
            return merged() && closed != null ? closed - startMs() : null;
        }
    }

    /** Whether a pull request goes into a first-step project and branch of the flow. */
    static boolean takes(@NonNull Flow flow, @NonNull StatsStore.PullRequestRow pr) {
        Flow.Step first = flow.steps().get(0);
        if (!first.jobs().matcher(pr.project()).matches() || "DECLINED".equals(pr.state())) {
            return false;
        }
        return pr.toBranch() == null || first.takes(pr.project(), pr.toBranch(), false);
    }

    /** The features of a flow whose pull request was active (open, merged, updated) at or after {@code since}. */
    @NonNull
    static List<Feature> features(
            @NonNull Flow flow,
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull Data data,
            long since,
            long nowMs) {
        Flow.Step first = flow.steps().get(0);
        Map<String, StatsStore.RunRow> byKey = new HashMap<>();
        Map<String, List<StatsStore.RunRow>> firstRuns = new HashMap<>(); // per project, oldest first
        List<StatsStore.RunRow> sorted = new ArrayList<>(runs);
        sorted.sort(Comparator.comparingLong(StatsStore.RunRow::startedMs));
        for (StatsStore.RunRow r : sorted) {
            byKey.put(key(r.job(), r.number()), r);
            if (first.takes(r)) {
                firstRuns.computeIfAbsent(r.project(), k -> new ArrayList<>()).add(r);
            }
        }
        Map<String, List<StatsStore.LinkRow>> incoming = new HashMap<>();
        for (StatsStore.LinkRow l : links) {
            incoming.computeIfAbsent(key(l.toJob(), l.toNumber()), k -> new ArrayList<>())
                    .add(l);
        }
        Map<String, Set<String>> commitsOf = new HashMap<>();
        for (StatsStore.CommitRow c : data.commits()) {
            commitsOf
                    .computeIfAbsent(key(c.job(), c.number()), k -> new HashSet<>())
                    .add(c.sha());
        }

        List<Feature> out = new ArrayList<>();
        for (StatsStore.PullRequestRow pr : data.pullRequests()) {
            if (!takes(flow, pr)) {
                continue;
            }
            boolean open = "OPEN".equals(pr.state());
            Long closed = pr.closedMs();
            long activity = closed != null ? closed : pr.updatedMs();
            if (!open && activity < since) {
                continue;
            }
            StatsStore.RunRow run = open ? null : firstRun(pr, firstRuns.get(pr.project()), commitsOf);
            FlowModel.Chain chain = run == null ? null : FlowModel.follow(flow, run, byKey, incoming, nowMs);
            out.add(feature(flow, pr, issuesOf(pr, data), chain, nowMs));
        }
        out.sort(Comparator.comparingLong(Feature::activityMs).reversed());
        return out;
    }

    /** The first run of the merge target that built the merge commit (its revision, or one of its commits). */
    @CheckForNull
    static StatsStore.RunRow firstRun(
            @NonNull StatsStore.PullRequestRow pr,
            @CheckForNull List<StatsStore.RunRow> candidates,
            @NonNull Map<String, Set<String>> commitsOf) {
        String sha = pr.mergeSha();
        if (sha == null || candidates == null) {
            return null;
        }
        for (StatsStore.RunRow r : candidates) { // oldest first
            String target = pr.toBranch();
            if (target != null && !target.equals(r.branch())) {
                continue;
            }
            String rev = r.revision();
            boolean built = rev != null && (rev.startsWith(sha) || (rev.length() >= 7 && sha.startsWith(rev)));
            if (built
                    || commitsOf
                            .getOrDefault(key(r.job(), r.number()), Set.of())
                            .contains(sha)) {
                return r;
            }
        }
        return null;
    }

    /** The issues of a pull request; with Jira, only those Jira knows (a key-like text that is no issue drops). */
    @NonNull
    static List<StatsStore.IssueRow> issuesOf(@NonNull StatsStore.PullRequestRow pr, @NonNull Data data) {
        List<StatsStore.IssueRow> out = new ArrayList<>();
        for (String k : pr.issueKeys()) {
            StatsStore.IssueRow i = data.issues().get(k);
            if (i == null) {
                out.add(new StatsStore.IssueRow(k, null, null, null, 0, null, 0)); // not read (yet)
            } else if (i.createdMs() > 0 || !data.jira()) {
                out.add(i);
            }
        }
        return out;
    }

    @NonNull
    static Feature feature(
            @NonNull Flow flow,
            @NonNull StatsStore.PullRequestRow pr,
            @NonNull List<StatsStore.IssueRow> issues,
            @CheckForNull FlowModel.Chain chain,
            long nowMs) {
        int n = flow.steps().size();
        List<Phase> phases = new ArrayList<>();
        Long taskCreated = null;
        for (StatsStore.IssueRow i : issues) {
            if (i.createdMs() > 0 && (taskCreated == null || i.createdMs() < taskCreated)) {
                taskCreated = i.createdMs();
            }
        }
        Long firstCommit = pr.firstCommitMs();
        Long closed = pr.closedMs();
        long workStart = firstCommit != null ? Math.min(firstCommit, pr.createdMs()) : pr.createdMs();
        // Backlog: task created -> first commit
        phases.add(taskCreated == null ? null : new Phase(Math.max(0, workStart - taskCreated), false));
        // Coding: first commit -> opened
        phases.add(firstCommit == null ? null : new Phase(Math.max(0, pr.createdMs() - workStart), false));
        // Review: opened -> merged (or now)
        boolean merged = "MERGED".equals(pr.state()) && closed != null;
        long mergedMs = merged && closed != null ? closed : nowMs;
        phases.add(new Phase(Math.max(0, mergedMs - pr.createdMs()), !merged));

        String status;
        Long lead = null;
        Long taskLead = null;
        if (!merged) {
            status = "in_review";
            for (int k = 0; k < n; k++) {
                phases.add(null);
            }
        } else if (chain == null) {
            status = "merged"; // no run built the merge commit (yet)
            phases.add(new Phase(Math.max(0, nowMs - mergedMs), true));
            for (int k = 1; k < n; k++) {
                phases.add(null);
            }
        } else {
            status = chain.status();
            List<FlowModel.Hit> hits = chain.hits();
            // first step: merged -> the run's end
            FlowModel.Hit h0 = hits.get(0);
            phases.add(new Phase(Math.max(0, h0.endMs() - mergedMs), false));
            for (int k = 1; k < n; k++) {
                if (k < hits.size()) {
                    FlowModel.Hit h = hits.get(k);
                    phases.add(new Phase(h.waitMs() + h.run().durationMs(), false));
                } else if (k == hits.size() && "waiting".equals(status)) {
                    phases.add(new Phase(Math.max(0, nowMs - hits.get(k - 1).endMs()), true));
                } else {
                    phases.add(null);
                }
            }
            Long toLast = chain.leadTo(n - 1);
            if ("delivered".equals(status) && toLast != null) {
                long end = chain.startMs() + toLast;
                lead = end - workStart;
                taskLead = taskCreated == null ? null : end - taskCreated;
            }
        }
        String row = flow.steps().get(0).rowLabel(pr.project());
        return new Feature(row, pr, issues, chain, status, phases, taskCreated, lead, taskLead);
    }

    /** The features JSON of a flow, or null when no pull request goes into it. */
    @CheckForNull
    static JSONObject compute(
            @NonNull Flow flow,
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull Data data,
            long since,
            long nowMs) {
        List<Feature> features = features(flow, runs, links, data, since, nowMs);
        if (features.isEmpty()) {
            return null;
        }
        JSONObject o = new JSONObject();
        JSONArray phaseNames = new JSONArray();
        phaseNames.addAll(PRE_PHASES);
        flow.steps().forEach(s -> phaseNames.add(s.name()));
        o.put("phases", phaseNames);
        o.put("jira", data.jira());

        JSONArray items = new JSONArray();
        for (Feature f : features.subList(0, Math.min(MAX_ITEMS, features.size()))) {
            items.add(itemJson(flow, f));
        }
        o.put("items", items);
        return o;
    }

    private static JSONObject itemJson(Flow flow, Feature f) {
        StatsStore.PullRequestRow pr = f.pr();
        JSONObject o = new JSONObject();
        o.put("row", f.row());
        o.put("project", pr.project());
        o.put("status", f.status());
        FlowModel.Chain chain = f.chain();
        o.put("failed_step", chain == null ? -1 : chain.failedStep());
        JSONObject p = new JSONObject();
        p.put("id", pr.id());
        p.put("title", pr.title());
        p.put("url", nul(pr.url()));
        p.put("author", nul(pr.author()));
        p.put("from", nul(pr.fromBranch()));
        p.put("to", nul(pr.toBranch()));
        p.put("state", pr.state());
        p.put("created_ms", pr.createdMs());
        p.put("closed_ms", nul(pr.closedMs()));
        p.put("first_commit_ms", nul(pr.firstCommitMs()));
        p.put("commits", pr.commits());
        o.put("pr", p);
        JSONArray issues = new JSONArray();
        for (StatsStore.IssueRow i : f.issues()) {
            JSONObject io = new JSONObject();
            io.put("key", i.key());
            io.put("url", nul(i.url()));
            io.put("summary", nul(i.summary()));
            io.put("type", nul(i.type()));
            io.put("status", nul(i.status()));
            io.put("created_ms", i.createdMs() > 0 ? (Object) i.createdMs() : JSONNull.getInstance());
            issues.add(io);
        }
        o.put("issues", issues);
        Long taskCreated = f.taskCreatedMs();
        o.put("start_ms", taskCreated != null ? taskCreated : f.startMs());
        JSONArray phases = new JSONArray();
        for (Phase ph : f.phases()) {
            if (ph == null) {
                phases.add(JSONNull.getInstance());
            } else {
                JSONObject po = new JSONObject();
                po.put("ms", ph.ms());
                po.put("running", ph.running());
                phases.add(po);
            }
        }
        o.put("phases", phases);
        o.put("lead_ms", nul(f.leadMs()));
        o.put("task_lead_ms", nul(f.taskLeadMs()));
        JSONArray runs = new JSONArray(); // the runs of the flow steps, for links
        if (chain != null) {
            for (FlowModel.Hit h : chain.hits()) {
                JSONObject r = new JSONObject();
                r.put("job", h.run().job());
                r.put("number", h.run().number());
                r.put("result", h.run().result());
                runs.add(r);
            }
        }
        o.put("runs", runs);
        return o;
    }

    private static Object nul(@CheckForNull Object v) {
        return v == null ? JSONNull.getInstance() : v;
    }

    private static String key(String job, int number) {
        return job + "#" + number;
    }
}
