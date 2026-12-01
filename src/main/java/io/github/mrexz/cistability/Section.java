package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One view (block) of the dashboard: a set of jobs, one row per matched job, its runs split into lanes.
 *
 * <p>This is the shape of the future global configuration (JCasC):
 *
 * <pre>
 * views:
 *   - name: Components
 *     jobs: 'components/(?&lt;name&gt;.+)-build'
 *     lanes:                                   # in order, first match wins
 *       - { name: Main,    branches: 'master|main' }
 *       - { name: Release, branches: 'release/.*|support/.*' }
 *       - { name: PR,      pullRequests: true }
 *       - { name: Dev,     branches: '.*' }
 * </pre>
 *
 * @param id stable key (JSON, CSS)
 * @param title shown on the page
 * @param jobs full name of a multibranch project or of a plain job; an optional {@code (?<name>...)} group
 *     gives the row label, else the row is the full name
 * @param lanes multibranch: how branch runs split into lanes, first match wins; a plain job has one lane,
 *     {@link #ALL}
 * @param alerts the view's alert rules, thresholds and watched lanes
 * @param targets where the view's alerts go
 */
public record Section(
        @NonNull String id,
        @NonNull String title,
        @NonNull Pattern jobs,
        @NonNull List<Lane> lanes,
        @NonNull AlertEngine.Settings alerts,
        @NonNull List<io.github.mrexz.cistability.config.NotifyTarget> targets) {

    /** A view with default alert settings and no notify targets (tests, examples). */
    public Section(@NonNull String id, @NonNull String title, @NonNull Pattern jobs, @NonNull List<Lane> lanes) {
        this(id, title, jobs, lanes, AlertEngine.Settings.defaults(), List.of());
    }

    /** The views configured in Manage Jenkins (UI or JCasC). */
    @NonNull
    public static List<Section> configured() {
        return CiStabilityConfiguration.get().sections();
    }

    /**
     * A lane rule: a pull-request rule takes every pull request (change request) of the project, a branch rule
     * the branches whose name matches.
     */
    public record Lane(
            @NonNull String key,
            @NonNull String name,
            @CheckForNull Pattern branches,
            boolean pullRequests) {

        static Lane branches(String name, String regex) {
            return new Lane(name.toLowerCase(java.util.Locale.ROOT), name, Pattern.compile(regex), false);
        }

        static Lane pullRequests(String name) {
            return new Lane(name.toLowerCase(java.util.Locale.ROOT), name, null, true);
        }

        boolean takes(@NonNull String branch, boolean pr) {
            if (pr) {
                return pullRequests;
            }
            return branches != null && branches.matcher(branch).matches();
        }
    }

    /** The lane of every run of a plain (non-multibranch) job. */
    public static final Lane ALL = new Lane("all", "All runs", null, false);

    /** Default lanes of a multibranch project. */
    public static final List<Lane> DEFAULT_LANES = List.of(
            Lane.branches("Main", "master|main"),
            Lane.branches("Release", "release/.*|releases/.*|support/.*"),
            Lane.pullRequests("PR"),
            Lane.branches("Dev", ".*"));

    /**
     * Example views: for tests and docs, not used at runtime (the configured views are, {@link #configured()});
     * {@code docs/example-casc.yml} is the same as JCasC.
     */
    public static final List<Section> EXAMPLE = List.of(
            new Section(
                    "components",
                    "Components",
                    Pattern.compile("components/(?<name>cp|cpc|ddb|ddb-model|kafka-gw|mpp-tdp-connectors|nfs-gw"
                            + "|s3-gw|table-gw|ui)-build"),
                    DEFAULT_LANES),
            new Section("image", "Image build", Pattern.compile("image-build"), DEFAULT_LANES),
            new Section("image-validation", "Image validation", Pattern.compile("promote-component"), DEFAULT_LANES));

    /** Where a run lands: view, row, lane. */
    public record Match(
            @NonNull Section section,
            @NonNull String row,
            @NonNull Lane lane) {}

    /** The row label of {@code project} in this view, or null when the view does not take it. */
    @CheckForNull
    public String rowLabel(@NonNull String project) {
        Matcher m = jobs.matcher(project);
        if (!m.matches()) {
            return null;
        }
        if (jobs.pattern().contains("(?<name>")) {
            String name = m.group("name");
            if (name != null && !name.isEmpty()) {
                return name;
            }
        }
        return project;
    }

    /**
     * The lane of a run, or null when no rule takes it.
     *
     * @param branch the branch item of a multibranch project, null for a plain job
     */
    @CheckForNull
    public Lane lane(@CheckForNull String branch, boolean pullRequest) {
        if (branch == null) {
            return ALL;
        }
        for (Lane l : lanes) {
            if (l.takes(branch, pullRequest)) {
                return l;
            }
        }
        return null;
    }

    /** The first view that takes the project and has a lane for the run, or null. */
    @CheckForNull
    public static Match match(
            @NonNull List<Section> sections, @NonNull String project, @CheckForNull String branch, boolean pr) {
        for (Section s : sections) {
            String row = s.rowLabel(project);
            if (row == null) {
                continue;
            }
            Lane lane = s.lane(branch, pr);
            if (lane != null) {
                return new Match(s, row, lane);
            }
        }
        return null;
    }

    /** The view that takes the project (whatever the branch), or null. */
    @CheckForNull
    public static Section of(@NonNull List<Section> sections, @NonNull String project) {
        for (Section s : sections) {
            if (s.rowLabel(project) != null) {
                return s;
            }
        }
        return null;
    }
}
