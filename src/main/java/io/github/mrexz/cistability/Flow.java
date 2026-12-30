package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.alert.LeadTimeRule;
import io.github.mrexz.cistability.config.NotifyTarget;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A delivery flow as the runtime model (built from {@link io.github.mrexz.cistability.config.FlowConfig}).
 *
 * @param leadTime the lead time alert of the flow
 * @param targets where the flow's alerts go
 * @param results what each run result means for a chain: passed, ignored or failed
 * @param pyramid how the History tab draws a chain of the flow; empty: a tier per step, a box per stage
 * @param pullRequestTitle the title of the tier of a chain's pull request (its own builds, before the first
 *     step) in the Lifecycle tab; null: "Pull request validation"
 * @param except the other flows whose runs start no chain of this one ({@link #continues}); empty: every run of
 *     the first step starts a chain
 */
public record Flow(
        @NonNull String id,
        @NonNull String title,
        @NonNull List<Step> steps,
        @NonNull LeadTimeRule leadTime,
        @NonNull List<NotifyTarget> targets,
        @NonNull List<Tier> pyramid,
        @NonNull Results results,
        @CheckForNull String pullRequestTitle,
        @NonNull List<Flow> except) {

    /** A flow every run of its first step starts a chain of. */
    public Flow(
            @NonNull String id,
            @NonNull String title,
            @NonNull List<Step> steps,
            @NonNull LeadTimeRule leadTime,
            @NonNull List<NotifyTarget> targets,
            @NonNull List<Tier> pyramid,
            @NonNull Results results,
            @CheckForNull String pullRequestTitle) {
        this(id, title, steps, leadTime, targets, pyramid, results, pullRequestTitle, List.of());
    }

    /** This flow, not starting a chain at a run that continues a chain of one of {@code others}. */
    @NonNull
    public Flow except(@NonNull List<Flow> others) {
        return new Flow(id, title, steps, leadTime, targets, pyramid, results, pullRequestTitle, List.copyOf(others));
    }

    /**
     * Whether a run continues a chain of one of the {@link #except} flows: it is a run of a later step of such a
     * flow and is linked, by that step's link kinds, to a job of the step before ({@code from}: the links of the
     * run to the runs it came from). Such a run is that flow's, it starts no chain here: the image build a
     * promotion merged is not a change of the image made by hand.
     */
    boolean continues(@NonNull StatsStore.RunRow r, @NonNull List<StatsStore.LinkRow> from) {
        for (Flow other : except) {
            for (int k = 1; k < other.steps().size(); k++) {
                Step step = other.steps().get(k);
                if (!step.takes(r)) {
                    continue;
                }
                Step before = other.steps().get(k - 1);
                for (StatsStore.LinkRow l : from) {
                    if (step.linkBy().contains(l.kind()) && before.takesJob(l.toJob())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A flow whose pull request tier has the default title. */
    public Flow(
            @NonNull String id,
            @NonNull String title,
            @NonNull List<Step> steps,
            @NonNull LeadTimeRule leadTime,
            @NonNull List<NotifyTarget> targets,
            @NonNull List<Tier> pyramid,
            @NonNull Results results) {
        this(id, title, steps, leadTime, targets, pyramid, results, null);
    }

    /**
     * What a run's result means for a chain of the flow: with a result in {@code passed} the run passes its step
     * (the chain goes on, the change can be delivered); with one in {@code ignored} the run does not count at
     * all (as if it had not run: a cancelled build is not a failed delivery); with any other it failed its step.
     */
    public record Results(
            @NonNull Set<String> passed, @NonNull Set<String> ignored) {

        /** The results a run can end with (hudson.model.Result). */
        public static final List<String> ALL = List.of("SUCCESS", "UNSTABLE", "FAILURE", "NOT_BUILT", "ABORTED");

        /** Only SUCCESS passes; an aborted or not built run does not count; unstable and failed runs fail. */
        public static final Results DEFAULT = new Results(Set.of("SUCCESS"), Set.of("ABORTED", "NOT_BUILT"));

        /** {@code passed}, {@code ignored} or {@code failed}. */
        @NonNull
        public String meaning(@CheckForNull String result) {
            return result != null && passed.contains(result)
                    ? "passed"
                    : result != null && ignored.contains(result) ? "ignored" : "failed";
        }
    }

    /** A flow with the default meaning of the results. */
    public Flow(
            @NonNull String id,
            @NonNull String title,
            @NonNull List<Step> steps,
            @NonNull LeadTimeRule leadTime,
            @NonNull List<NotifyTarget> targets,
            @NonNull List<Tier> pyramid) {
        this(id, title, steps, leadTime, targets, pyramid, Results.DEFAULT);
    }

    /** Whether a run with this result passed its step: the chain goes on to the next one. */
    public boolean passes(@CheckForNull String result) {
        return "passed".equals(results.meaning(result));
    }

    /** Whether a run with this result does not count for the flow (e.g. a cancelled build). */
    public boolean ignores(@CheckForNull String result) {
        return "ignored".equals(results.meaning(result));
    }

    /** A flow without alerts (tests). */
    public Flow(@NonNull String id, @NonNull String title, @NonNull List<Step> steps) {
        this(id, title, steps, new LeadTimeRule(), List.of());
    }

    /** A flow without a configured pyramid: the History tab draws a tier per step. */
    public Flow(
            @NonNull String id,
            @NonNull String title,
            @NonNull List<Step> steps,
            @NonNull LeadTimeRule leadTime,
            @NonNull List<NotifyTarget> targets) {
        this(id, title, steps, leadTime, targets, List.of());
    }

    /** A tier of the flow's pyramid: its boxes left to right; planned: drawn dashed, nothing runs yet. */
    public record Tier(
            @NonNull String title, boolean planned, @NonNull List<Box> boxes) {}

    /**
     * A box of a tier.
     *
     * @param step the index of the flow's step whose run the box shows; -1: nothing behind it
     * @param stages the stages of that run it stands for; null: the whole run
     * @param parallel drawn beside the boxes before it
     */
    public record Box(
            @NonNull String name, int step, @CheckForNull Pattern stages, boolean parallel) {

        boolean takes(@NonNull String stage) {
            return stages != null && stages.matcher(stage).matches();
        }
    }

    static final Pattern DEFAULT_MAIN = Pattern.compile("master|main");

    /**
     * @param branches multibranch branches that take part; null: {@link #DEFAULT_MAIN}
     * @param linkBy link kinds that tie a run of this step to the previous step's run
     * @param waitWarningMs a wait for this step (after the previous one, or in the queue) of this long or more is
     *     highlighted in the Lifecycle tab; 0: never
     * @param producedLog what a run of this step produced, from its console log: looked for in each line (the name:
     *     its group {@code name}, else its first group, else the match); null: the log is not read
     * @param producedKind what those names are listed as; null: "artifact"
     */
    public record Step(
            @NonNull String name,
            @NonNull Pattern jobs,
            @CheckForNull Pattern branches,
            @NonNull Set<String> linkBy,
            long waitWarningMs,
            @CheckForNull Pattern producedLog,
            @CheckForNull String producedKind) {

        /** A step whose runs' logs are not read. */
        public Step(
                @NonNull String name,
                @NonNull Pattern jobs,
                @CheckForNull Pattern branches,
                @NonNull Set<String> linkBy,
                long waitWarningMs) {
            this(name, jobs, branches, linkBy, waitWarningMs, null, null);
        }

        /** A step whose waits are never highlighted. */
        public Step(
                @NonNull String name,
                @NonNull Pattern jobs,
                @CheckForNull Pattern branches,
                @NonNull Set<String> linkBy) {
            this(name, jobs, branches, linkBy, 0);
        }

        /** Whether a run of this project / branch is a run of this step. Pull requests never are. */
        boolean takes(@NonNull String project, @CheckForNull String branch, boolean pr) {
            if (!jobs.matcher(project).matches()) {
                return false;
            }
            if (branch == null) {
                return true; // a plain job
            }
            if (pr) {
                return false;
            }
            return (branches != null ? branches : DEFAULT_MAIN).matcher(branch).matches();
        }

        boolean takes(@NonNull StatsStore.RunRow r) {
            return takes(r.project(), r.branch(), r.pr());
        }

        /**
         * Whether a job by its full name is one of this step: a plain job the step names, or a branch job
         * ({@code project/branch}) of a multibranch project it names, on a branch that takes part.
         */
        boolean takesJob(@NonNull String fullName) {
            if (jobs.matcher(fullName).matches()) {
                return true;
            }
            int slash = fullName.lastIndexOf('/');
            return slash > 0 && takes(fullName.substring(0, slash), fullName.substring(slash + 1), false);
        }

        /** The row label of a first-step project: the {@code (?<name>...)} group, else the full name. */
        @NonNull
        String rowLabel(@NonNull String project) {
            Matcher m = jobs.matcher(project);
            if (m.matches() && jobs.pattern().contains("(?<name>")) {
                String name = m.group("name");
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
            return project;
        }
    }

    /** Whether any step takes runs of this project (so they are recorded). */
    boolean tracks(@NonNull String project) {
        return steps.stream().anyMatch(s -> s.jobs().matcher(project).matches());
    }
}
