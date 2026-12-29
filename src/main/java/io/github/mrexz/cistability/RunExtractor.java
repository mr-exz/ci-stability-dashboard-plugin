package io.github.mrexz.cistability;

import com.cloudbees.workflow.rest.external.RunExt;
import com.cloudbees.workflow.rest.external.StageNodeExt;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Job;
import hudson.model.Result;
import hudson.model.Run;
import hudson.scm.ChangeLogSet;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.branch.MultiBranchProject;
import jenkins.scm.RunWithSCM;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMRevisionAction;
import jenkins.scm.api.mixin.ChangeRequestSCMHead;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;

/** Turns a finished run of a tracked job into a stored row, with its Pipeline stages. */
final class RunExtractor {

    private static final Logger LOGGER = Logger.getLogger(RunExtractor.class.getName());

    private RunExtractor() {}

    /** Where a job sits: its project (multibranch project or the job itself), branch, PR flag. */
    record JobKey(@NonNull String project, @CheckForNull String branch, boolean pr) {}

    @NonNull
    static JobKey key(@NonNull Job<?, ?> job) {
        if (job.getParent() instanceof MultiBranchProject<?, ?> mbp) {
            SCMHead head = SCMHead.HeadByItem.findHead(job);
            // the head name is the real branch ("release/1.0"); the item name is URL-encoded ("release%2F1.0")
            String branch = head != null ? head.getName() : job.getName();
            return new JobKey(mbp.getFullName(), branch, head instanceof ChangeRequestSCMHead);
        }
        return new JobKey(job.getFullName(), null, false);
    }

    /**
     * Whether a view tracks this job (cheap: no build is loaded). Every branch of a tracked project is stored;
     * lanes are applied when the page is built, so changing lane rules needs no recalculation.
     */
    static boolean tracked(@NonNull Job<?, ?> job, @NonNull Predicate<String> trackedProject) {
        return trackedProject.test(key(job).project());
    }

    /** The row (with stages) of a finished run of a tracked job, else null. */
    @CheckForNull
    static StatsStore.Recorded extract(@NonNull Run<?, ?> run, @NonNull Predicate<String> trackedProject) {
        Result result = run.getResult();
        if (result == null || run.isBuilding()) {
            return null; // only finished runs are stored
        }
        JobKey k = key(run.getParent());
        if (!trackedProject.test(k.project())) {
            return null;
        }
        long duration = run.getDuration();
        if (duration <= 0) {
            duration = Math.max(0, System.currentTimeMillis() - run.getStartTimeInMillis());
        }
        String job = run.getParent().getFullName();
        StatsStore.RunRow row = new StatsStore.RunRow(
                job,
                run.getNumber(),
                k.project(),
                k.branch(),
                k.pr(),
                revision(run),
                run.getTimeInMillis(),
                duration,
                result.toString());
        return new StatsStore.Recorded(
                row,
                stages(run, job),
                RunLinks.of(run, job),
                k.pr() ? List.of() : commits(run),
                ProducedAction.of(run, job, logRules(k)));
    }

    /** The flow steps a run of this job is a run of, that read what it produced from its console log. */
    @NonNull
    static List<Flow.Step> logRules(@NonNull JobKey k) {
        List<Flow.Step> out = new ArrayList<>();
        for (Flow f : CiStabilityConfiguration.get().flows()) {
            for (Flow.Step s : f.steps()) {
                if (s.producedLog() != null && s.takes(k.project(), k.branch(), k.pr())) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    static final int MAX_COMMITS = 500;

    /**
     * The commits of a run's changelog (ids, as the SCM reports them): a merged pull request is tied to the first
     * branch run that built its merge commit. Empty when the run has no changelog or it cannot be read.
     */
    @NonNull
    static List<String> commits(@NonNull Run<?, ?> run) {
        if (!(run instanceof RunWithSCM<?, ?> scm)) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        try {
            for (ChangeLogSet<? extends ChangeLogSet.Entry> set : scm.getChangeSets()) {
                for (ChangeLogSet.Entry e : set) {
                    String id = e.getCommitId();
                    if (id != null && !id.isBlank() && out.size() < MAX_COMMITS) {
                        out.add(id.trim());
                    }
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "CI stability: no changelog for " + run.getExternalizableId(), e);
        }
        return new ArrayList<>(out);
    }

    /** The SCM revision a multibranch run built (a commit, or PR head + target), when recorded. */
    @CheckForNull
    private static String revision(@NonNull Run<?, ?> run) {
        SCMRevisionAction a = run.getAction(SCMRevisionAction.class);
        return a == null ? null : a.getRevision().toString(); // getRevision() is @NonNull in scm-api
    }

    /**
     * The stages of a Pipeline run as Stage View sees them (top-level and parallel stages, in order). Empty for
     * other runs, and when the flow graph cannot be read: the run is stored anyway.
     */
    @NonNull
    static List<StatsStore.StageRow> stages(@NonNull Run<?, ?> run, @NonNull String job) {
        if (!(run instanceof WorkflowRun wr)) {
            return List.of();
        }
        List<StatsStore.StageRow> out = new ArrayList<>();
        try {
            RunExt ext = RunExt.create(wr);
            List<StageNodeExt> stages = ext.getStages();
            if (stages == null) {
                return List.of();
            }
            int idx = 0;
            for (StageNodeExt s : stages) {
                if (s.getName() == null || s.getStatus() == null) {
                    continue;
                }
                out.add(new StatsStore.StageRow(
                        job,
                        run.getNumber(),
                        idx++,
                        s.getName(),
                        s.getStatus().name(),
                        s.getStartTimeMillis(),
                        Math.max(0, s.getDurationMillis())));
            }
        } catch (RuntimeException | LinkageError e) {
            LOGGER.log(Level.FINE, "CI stability: no stages for " + run.getExternalizableId(), e);
            return List.of();
        }
        return out;
    }
}
