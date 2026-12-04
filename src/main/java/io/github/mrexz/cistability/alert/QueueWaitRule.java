package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Alert rule "Queue wait": a build has waited in the Jenkins build queue longer than the limit (the longest
 * waiting one counts; the quiet period is not waiting). Checked every minute.
 */
public class QueueWaitRule extends AbstractDescribableImpl<QueueWaitRule> {

    private boolean enabled = true;
    private int warningMinutes = 5;
    private int criticalMinutes = 15;

    @DataBoundConstructor
    public QueueWaitRule() {}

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

    /** 0: no critical level. */
    public int getCriticalMinutes() {
        return criticalMinutes;
    }

    @DataBoundSetter
    public void setCriticalMinutes(int criticalMinutes) {
        this.criticalMinutes = criticalMinutes;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<QueueWaitRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Queue wait";
        }
    }
}
