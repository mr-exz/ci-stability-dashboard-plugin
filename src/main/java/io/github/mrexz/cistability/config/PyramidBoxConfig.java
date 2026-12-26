package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * One box of a tier of a flow's pyramid (the History tab): a name, and what it stands for: the stages (a regex on
 * the stage name) of the run of a step of the flow. Without stages: the whole run of the step. Without a step: a
 * box with nothing behind it (a planned one).
 */
public class PyramidBoxConfig extends AbstractDescribableImpl<PyramidBoxConfig> {

    private final String name;
    private String step;
    private String stages;
    private boolean parallel;

    @DataBoundConstructor
    public PyramidBoxConfig(String name) {
        this.name = Util.fixEmptyAndTrim(name);
    }

    public String getName() {
        return name;
    }

    public String getStep() {
        return step;
    }

    /** The name of the flow's step whose run this box shows. */
    @DataBoundSetter
    public void setStep(String step) {
        this.step = Util.fixEmptyAndTrim(step);
    }

    public String getStages() {
        return stages;
    }

    /** Regex on the stage name: the stages of that run this box stands for; empty: the whole run. */
    @DataBoundSetter
    public void setStages(String stages) {
        this.stages = Util.fixEmptyAndTrim(stages);
    }

    public boolean isParallel() {
        return parallel;
    }

    /** Drawn as running beside the boxes before it, not after them. */
    @DataBoundSetter
    public void setParallel(boolean parallel) {
        this.parallel = parallel;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<PyramidBoxConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Box";
        }

        public FormValidation doCheckName(@QueryParameter String value) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error("What the box says")
                    : FormValidation.ok();
        }

        public FormValidation doCheckStages(@QueryParameter String value) {
            return ViewConfig.checkRegex(value);
        }
    }
}
