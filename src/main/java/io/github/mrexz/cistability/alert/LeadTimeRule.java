package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Lead time": The newest chain of a row took longer than the limit from its first run to the last step: a delivered chain by its lead time, one still in progress by the time so far, so a stuck chain alerts before it ends. Failed and stopped chains are skipped. Recovers when a later chain is within it. */
public class LeadTimeRule extends AbstractDescribableImpl<LeadTimeRule> {

    private boolean enabled = false; // off by default: the right limit depends on the jobs
    private int warningMinutes = 120;
    private int criticalMinutes = 240;

    @DataBoundConstructor
    public LeadTimeRule() {}

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getWarningMinutes() {
        return warningMinutes;
    }

    @DataBoundSetter
    public void setWarningMinutes(int warningMinutes) {
        this.warningMinutes = warningMinutes;
    }

    public int getCriticalMinutes() {
        return criticalMinutes;
    }

    @DataBoundSetter
    public void setCriticalMinutes(int criticalMinutes) {
        this.criticalMinutes = criticalMinutes;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<LeadTimeRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Lead time";
        }
    }
}
