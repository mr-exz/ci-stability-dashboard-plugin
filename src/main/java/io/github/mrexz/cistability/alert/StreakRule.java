package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Red streak": Failed (or unstable) runs in a row on a branch; aborted runs neither count nor break the streak. Fires right after the run, recovers on the next green run. */
public class StreakRule extends AbstractDescribableImpl<StreakRule> {

    private boolean enabled = true;
    private int warning = 2;
    private int critical = 3;

    @DataBoundConstructor
    public StreakRule() {}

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
    public static class DescriptorImpl extends Descriptor<StreakRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Red streak";
        }
    }
}
