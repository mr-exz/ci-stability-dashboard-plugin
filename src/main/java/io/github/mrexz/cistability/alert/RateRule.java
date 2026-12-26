package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Success rate": Success rate of the last 7 days (SUCCESS / SUCCESS+UNSTABLE+FAILURE) below a threshold. Needs at least minRuns decided runs in the 7 days. */
public class RateRule extends AbstractDescribableImpl<RateRule> {

    private boolean enabled = true;
    private int warningPercent = 90;
    private int criticalPercent = 75;
    private int minRuns = 5;

    @DataBoundConstructor
    public RateRule() {}

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getWarningPercent() {
        return warningPercent;
    }

    @DataBoundSetter
    public void setWarningPercent(int warningPercent) {
        this.warningPercent = warningPercent;
    }

    public int getCriticalPercent() {
        return criticalPercent;
    }

    @DataBoundSetter
    public void setCriticalPercent(int criticalPercent) {
        this.criticalPercent = criticalPercent;
    }

    public int getMinRuns() {
        return minRuns;
    }

    @DataBoundSetter
    public void setMinRuns(int minRuns) {
        this.minRuns = minRuns;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<RateRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Success rate";
        }
    }
}
