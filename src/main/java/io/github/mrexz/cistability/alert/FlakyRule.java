package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Flakiness": Flaky revisions in the last 7 days: a revision that failed and passed on a rerun of the same revision. Only for jobs that record revisions (multibranch). */
public class FlakyRule extends AbstractDescribableImpl<FlakyRule> {

    private boolean enabled = true;
    private int warning = 2;
    private int critical = 5;

    @DataBoundConstructor
    public FlakyRule() {}

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getWarning() {
        return warning;
    }

    @DataBoundSetter
    public void setWarning(int warning) {
        this.warning = warning;
    }

    public int getCritical() {
        return critical;
    }

    @DataBoundSetter
    public void setCritical(int critical) {
        this.critical = critical;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<FlakyRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Flakiness";
        }
    }
}
