package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import io.github.mrexz.cistability.Flow;
import io.github.mrexz.cistability.alert.LeadTimeRule;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * A delivery flow: ordered steps across jobs, e.g. "built on main → deployed to staging → deployed to prod". A
 * chain starts at a run of the first step and follows the run links to the next steps; its lead time is from the
 * first run's start to each step's successful end. The lead time alert watches the newest chain of each row and
 * goes to the flow's own notify targets.
 */
public class FlowConfig extends AbstractDescribableImpl<FlowConfig> {

    private final String name;
    private List<FlowStepConfig> steps = new ArrayList<>();
    private LeadTimeRule leadTime = new LeadTimeRule();
    private List<NotifyTarget> notify = new ArrayList<>();
    private List<PyramidTierConfig> pyramid = new ArrayList<>();
    private String passed;
    private String pullRequestTitle;
    private String failed;
    private String ignored;
    private boolean skipRunsOfOtherFlows;

    @DataBoundConstructor
    public FlowConfig(String name) {
        this.name = Util.fixEmptyAndTrim(name);
    }

    protected Object readResolve() {
        if (steps == null) {
            steps = new ArrayList<>();
        }
        if (leadTime == null) {
            leadTime = new LeadTimeRule();
        }
        if (notify == null) {
            notify = new ArrayList<>();
        }
        if (pyramid == null) {
            pyramid = new ArrayList<>();
        }
        return this;
    }

    public String getName() {
        return name;
    }

    @NonNull
    public List<FlowStepConfig> getSteps() {
        return steps;
    }

    @DataBoundSetter
    public void setSteps(List<FlowStepConfig> steps) {
        this.steps = steps == null ? new ArrayList<>() : new ArrayList<>(steps);
    }

    @NonNull
    public LeadTimeRule getLeadTime() {
        return leadTime;
    }

    @DataBoundSetter
    public void setLeadTime(LeadTimeRule leadTime) {
        this.leadTime = leadTime == null ? new LeadTimeRule() : leadTime;
    }

    @NonNull
    public List<NotifyTarget> getNotify() {
        return notify;
    }

    /** Where the flow's lead time alerts go. */
    @DataBoundSetter
    public void setNotify(List<NotifyTarget> notify) {
        this.notify = notify == null ? new ArrayList<>() : new ArrayList<>(notify);
    }

    @NonNull
    public List<PyramidTierConfig> getPyramid() {
        return pyramid;
    }

    /**
     * How the History tab draws a chain of this flow: tiers of boxes, each box some stages of a step's run.
     * Empty: a tier per step, a box per stage.
     */
    @DataBoundSetter
    public void setPyramid(List<PyramidTierConfig> pyramid) {
        this.pyramid = pyramid == null ? new ArrayList<>() : new ArrayList<>(pyramid);
    }

    public String getPullRequestTitle() {
        return pullRequestTitle;
    }

    /**
     * The title of the tier the Lifecycle tab draws above the flow's first step for a chain's pull request (its
     * own builds). Empty: "Pull request validation".
     */
    @DataBoundSetter
    public void setPullRequestTitle(String pullRequestTitle) {
        this.pullRequestTitle = Util.fixEmptyAndTrim(pullRequestTitle);
    }

    public boolean isSkipRunsOfOtherFlows() {
        return skipRunsOfOtherFlows;
    }

    /**
     * A run of the first step that continues a chain of another flow (it is a run of a later step of that flow,
     * linked to its step before) starts no chain of this one. For a flow of the changes made directly where
     * another flow ends: the image's own pull requests, beside the components promoted into it.
     */
    @DataBoundSetter
    public void setSkipRunsOfOtherFlows(boolean skipRunsOfOtherFlows) {
        this.skipRunsOfOtherFlows = skipRunsOfOtherFlows;
    }

    public String getPassed() {
        return passed;
    }

    /**
     * The run results with which a run passes its step, comma-separated (e.g. {@code SUCCESS, UNSTABLE}): the
     * chain goes on to the next step and the change can be delivered. Empty: {@code SUCCESS}, which always passes.
     */
    @DataBoundSetter
    public void setPassed(String passed) {
        this.passed = Util.fixEmptyAndTrim(passed);
    }

    public String getFailed() {
        return failed;
    }

    /** The results with which a run fails its step. Empty: {@code UNSTABLE, FAILURE}. */
    @DataBoundSetter
    public void setFailed(String failed) {
        this.failed = Util.fixEmptyAndTrim(failed);
    }

    public String getIgnored() {
        return ignored;
    }

    /**
     * The results with which a run does not count for the flow, as if it had not run (a cancelled build is not
     * a failed delivery). Empty: {@code ABORTED, NOT_BUILT}.
     */
    @DataBoundSetter
    public void setIgnored(String ignored) {
        this.ignored = Util.fixEmptyAndTrim(ignored);
    }

    private static List<String> names(String list) {
        List<String> out = new ArrayList<>();
        if (list != null) {
            for (String r : list.split(",")) {
                String v = r.trim().toUpperCase(Locale.ROOT);
                if (Flow.Results.ALL.contains(v)) {
                    out.add(v);
                }
            }
        }
        return out;
    }

    /**
     * What each result means: the defaults ({@link Flow.Results#DEFAULT}), then the results named in
     * {@code ignored}, {@code failed} and {@code passed}, a later list winning; SUCCESS always passes.
     */
    @NonNull
    public Flow.Results results() {
        Map<String, String> m = new HashMap<>();
        Flow.Results.ALL.forEach(r -> m.put(r, Flow.Results.DEFAULT.meaning(r)));
        names(ignored).forEach(r -> m.put(r, "ignored"));
        names(failed).forEach(r -> m.put(r, "failed"));
        names(passed).forEach(r -> m.put(r, "passed"));
        m.put("SUCCESS", "passed");
        Set<String> p = new HashSet<>();
        Set<String> i = new HashSet<>();
        m.forEach((r, meaning) -> {
            if ("passed".equals(meaning)) {
                p.add(r);
            } else if ("ignored".equals(meaning)) {
                i.add(r);
            }
        });
        return new Flow.Results(Set.copyOf(p), Set.copyOf(i));
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<FlowConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Delivery flow";
        }

        private static FormValidation checkResults(String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            for (String r : v.split(",")) {
                if (!Flow.Results.ALL.contains(r.trim().toUpperCase(Locale.ROOT))) {
                    return FormValidation.error(
                            "Unknown result '" + r.trim() + "': use " + String.join(", ", Flow.Results.ALL));
                }
            }
            return FormValidation.ok();
        }

        public FormValidation doCheckPassed(@QueryParameter String value) {
            return checkResults(value);
        }

        public FormValidation doCheckFailed(@QueryParameter String value) {
            return checkResults(value);
        }

        public FormValidation doCheckIgnored(@QueryParameter String value) {
            return checkResults(value);
        }
    }
}
