package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Queue length": more builds wait in the Jenkins build queue than the limit. Checked every minute. */
public class QueueLengthRule extends AbstractDescribableImpl<QueueLengthRule> {

    private boolean enabled = true;
    private int warning = 10;
    private int critical = 30;

    @DataBoundConstructor
    public QueueLengthRule() {}

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Warning when more builds than this wait. */
    public int getWarning() {
        return warning;
    }

    @DataBoundSetter
    public void setWarning(int warning) {
        this.warning = warning;
    }

    /** Critical when more builds than this wait; 0: no critical level. */
    public int getCritical() {
        return critical;
    }

    @DataBoundSetter
    public void setCritical(int critical) {
        this.critical = critical;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<QueueLengthRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Queue length";
        }
    }
}
