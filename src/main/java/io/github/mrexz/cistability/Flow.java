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
 * @param pyramid how the History tab draws a chain of the flow; empty: a tier per step, a box per stage
 */
public record Flow(
        @NonNull String id,
        @NonNull String title,
        @NonNull List<Step> steps,
        @NonNull LeadTimeRule leadTime,
        @NonNull List<NotifyTarget> targets,
        @NonNull List<Tier> pyramid) {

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
     */
    public record Step(
            @NonNull String name,
            @NonNull Pattern jobs,
            @CheckForNull Pattern branches,
            @NonNull Set<String> linkBy) {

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
