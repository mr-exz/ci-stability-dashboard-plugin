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
 */
public record Flow(
        @NonNull String id,
        @NonNull String title,
        @NonNull List<Step> steps,
        @NonNull LeadTimeRule leadTime,
        @NonNull List<NotifyTarget> targets) {

    /** A flow without alerts (tests). */
    public Flow(@NonNull String id, @NonNull String title, @NonNull List<Step> steps) {
        this(id, title, steps, new LeadTimeRule(), List.of());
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
