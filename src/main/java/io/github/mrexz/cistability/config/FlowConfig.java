package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.ArrayList;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * A delivery flow: ordered steps across jobs, e.g. "built on main → deployed to staging → deployed to prod". A
 * chain starts at a run of the first step and follows the run links to the next steps; its lead time is from the
 * first run's start to each step's successful end.
 */
public class FlowConfig extends AbstractDescribableImpl<FlowConfig> {

    private final String name;
    private List<FlowStepConfig> steps = new ArrayList<>();

    @DataBoundConstructor
    public FlowConfig(String name) {
        this.name = Util.fixEmptyAndTrim(name);
    }

    protected Object readResolve() {
        if (steps == null) {
            steps = new ArrayList<>();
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

    @Extension
    public static class DescriptorImpl extends Descriptor<FlowConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Delivery flow";
        }
    }
}
