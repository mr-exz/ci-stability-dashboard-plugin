package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Duration regression": Median (or p90) duration of the successful runs of the last 7 days against the 7 days before, as an increase in percent. Needs at least minRuns successful runs in each window. */
public class DurationRule extends AbstractDescribableImpl<DurationRule> {

    private boolean enabled = true;
    private String statistic = "median";
    private int warningPercent = 25;
    private int criticalPercent = 50;
    private int minRuns = 5;

    @DataBoundConstructor
    public DurationRule() {}

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getStatistic() {
        return statistic;
    }

    @DataBoundSetter
    public void setStatistic(String statistic) {
        this.statistic = statistic;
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
    public static class DescriptorImpl extends Descriptor<DurationRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Duration regression";
        }

        public hudson.util.ListBoxModel doFillStatisticItems() {
            hudson.util.ListBoxModel m = new hudson.util.ListBoxModel();
            m.add("Median", "median");
            m.add("p90", "p90");
            return m;
        }
    }
}
