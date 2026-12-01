package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import io.github.mrexz.cistability.alert.LeadTimeRule;
import java.util.ArrayList;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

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

    @Extension
    public static class DescriptorImpl extends Descriptor<FlowConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Delivery flow";
        }
    }
}
