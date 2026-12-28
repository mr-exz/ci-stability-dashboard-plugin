package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Job;
import hudson.model.Queue;
import hudson.model.Run;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * What a waiting chain waits for, as Jenkins has it now. The store only holds finished runs, so a chain whose next
 * step has no stored run is "waiting" whether that step's build sits in the Jenkins queue (a job that takes one
 * build at a time works its queue off one by one), runs, or was not started at all. This looks at the queue and at
 * the builds in progress of the next step's jobs and ties them to the chain by the step's links, as
 * {@link FlowModel} ties finished runs.
 *
 * <p>Read as the current user: Jenkins lists only the queue items and jobs they may see.
 */
final class LiveRuns {

    private static final Logger LOGGER = Logger.getLogger(LiveRuns.class.getName());

    static final String QUEUED = "queued";
    static final String RUNNING = "running";

    /** How far back from a job's last build the builds in progress are looked for. */
    static final int MAX_IN_PROGRESS = 50;

    private LiveRuns() {}

    /**
     * A build that has not finished: in the queue ({@code number} 0) or running.
     *
     * @param sinceMs when it entered the queue, or started
     * @param why Jenkins' reason a queued build waits
     * @param links its links to other runs ({@link RunLinks})
     */
    record Live(
            @NonNull String state,
            @NonNull String job,
            int number,
            @NonNull String project,
            @CheckForNull String branch,
            boolean pr,
            long sinceMs,
            @CheckForNull String why,
            @NonNull List<StatsStore.LinkRow> links) {

        boolean queued() {
            return QUEUED.equals(state);
        }
    }

    /**
     * Adds {@code live} to every waiting chain whose next step has a build in the queue or running: {@code state}
     * (queued, running), {@code job}, {@code number} (null in the queue), {@code since_ms}, {@code why},
     * and for a queued one {@code ahead} (builds of that job queued before it) and {@code running} (builds of that
     * job in progress).
     */
    static void attach(@NonNull JSONArray flowsJson, @NonNull List<Flow> flows, @NonNull List<Live> live) {
        if (live.isEmpty()) {
            return;
        }
        Map<String, Flow> byId = new HashMap<>();
        flows.forEach(f -> byId.put(f.id(), f));
        for (Object fo : flowsJson) {
            JSONObject fj = (JSONObject) fo;
            Flow flow = byId.get(fj.getString("id"));
            if (flow == null) {
                continue;
            }
            for (Object co : fj.getJSONArray("chains")) {
                JSONObject chain = (JSONObject) co;
                JSONArray hits = chain.getJSONArray("hits");
                if (!"waiting".equals(chain.getString("status"))
                        || hits.size() >= flow.steps().size()) {
                    continue;
                }
                JSONObject last = hits.getJSONObject(hits.size() - 1);
                Live l = find(flow.steps().get(hits.size()), last.getString("job"), last.getInt("number"), live);
                if (l != null) {
                    chain.put("live", json(l, live));
                }
            }
        }
    }

    /** The build of a step linked to a run: a running one before a queued one, the oldest first. */
    @CheckForNull
    static Live find(@NonNull Flow.Step step, @NonNull String job, int number, @NonNull List<Live> live) {
        return live.stream()
                .filter(l -> step.takes(l.project(), l.branch(), l.pr()))
                .filter(l -> l.links().stream()
                        .anyMatch(k ->
                                step.linkBy().contains(k.kind()) && k.toJob().equals(job) && k.toNumber() == number))
                .min(Comparator.comparing(Live::queued).thenComparingLong(Live::sinceMs))
                .orElse(null);
    }

    private static JSONObject json(Live l, List<Live> all) {
        JSONObject o = new JSONObject();
        o.put("state", l.state());
        o.put("job", l.job());
        o.put("number", l.queued() ? JSONNull.getInstance() : (Object) l.number());
        o.put("since_ms", l.sinceMs());
        o.put("why", l.why() == null ? JSONNull.getInstance() : l.why());
        if (l.queued()) {
            long ahead = all.stream()
                    .filter(x -> x != l && x.queued() && x.job().equals(l.job()) && x.sinceMs() <= l.sinceMs())
                    .count();
            long running = all.stream()
                    .filter(x -> !x.queued() && x.job().equals(l.job()))
                    .count();
            o.put("ahead", ahead);
            o.put("running", running);
        }
        return o;
    }

    /**
     * The steps the waiting chains wait for (their next steps); empty when nothing waits, so Jenkins is not asked.
     */
    @NonNull
    static List<Flow.Step> awaited(@NonNull JSONArray flowsJson, @NonNull List<Flow> flows) {
        Map<String, Flow> byId = new HashMap<>();
        flows.forEach(f -> byId.put(f.id(), f));
        Set<Flow.Step> out = new LinkedHashSet<>();
        for (Object fo : flowsJson) {
            JSONObject fj = (JSONObject) fo;
            Flow flow = byId.get(fj.getString("id"));
            if (flow == null) {
                continue;
            }
            for (Object co : fj.getJSONArray("chains")) {
                JSONObject chain = (JSONObject) co;
                int next = chain.getJSONArray("hits").size();
                if ("waiting".equals(chain.getString("status"))
                        && next < flow.steps().size()) {
                    out.add(flow.steps().get(next));
                }
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * The builds of these steps' jobs that Jenkins has in its queue or in progress now. The jobs with builds in
     * progress are looked up among {@code knownJobs} (the jobs with stored runs: no walk over every job of
     * Jenkins). Never throws: what cannot be read is left out.
     */
    @NonNull
    static List<Live> snapshot(
            @NonNull List<Flow.Step> steps, @NonNull Set<String> knownJobs) {
        List<Live> out = new ArrayList<>();
        if (steps.isEmpty()) {
            return out;
        }
        Jenkins jenkins = Jenkins.get();
        try {
            for (Queue.Item item : jenkins.getQueue().getItems()) {
                if (!(item.task instanceof Job<?, ?> job)) {
                    continue;
                }
                RunExtractor.JobKey k = RunExtractor.key(job);
                if (steps.stream().noneMatch(s -> s.takes(k.project(), k.branch(), k.pr()))) {
                    continue;
                }
                String name = job.getFullName();
                out.add(new Live(
                        QUEUED,
                        name,
                        0,
                        k.project(),
                        k.branch(),
                        k.pr(),
                        item.getInQueueSince(),
                        why(item),
                        RunLinks.ofQueued(item, name)));
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "CI stability: cannot read the build queue", e);
        }
        for (String name : knownJobs) {
            try {
                if (steps.stream().noneMatch(s -> s.takesJob(name))) {
                    continue;
                }
                Job<?, ?> job = jenkins.getItemByFullName(name, Job.class); // null: gone, or hidden from this user
                if (job == null) {
                    continue;
                }
                RunExtractor.JobKey k = RunExtractor.key(job);
                if (steps.stream().noneMatch(s -> s.takes(k.project(), k.branch(), k.pr()))) {
                    continue;
                }
                Run<?, ?> run = job.getLastBuild();
                if (run != null && !run.isBuilding()) {
                    run = run.getPreviousBuildInProgress();
                }
                for (int n = 0; run != null && n < MAX_IN_PROGRESS; n++, run = run.getPreviousBuildInProgress()) {
                    out.add(new Live(
                            RUNNING,
                            name,
                            run.getNumber(),
                            k.project(),
                            k.branch(),
                            k.pr(),
                            run.getStartTimeInMillis(),
                            null,
                            RunLinks.of(run, name)));
                }
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, "CI stability: cannot read the builds in progress of " + name, e);
            }
        }
        return out;
    }

    @CheckForNull
    private static String why(Queue.Item item) {
        try {
            String w = item.getWhy();
            if (w == null || w.isBlank()) {
                return null;
            }
            return w.length() > 300 ? w.substring(0, 300) : w;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
