package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Alert rule "Build time": The newest finished run of a branch took longer than the limit (successful, failed or unstable; aborted runs are skipped). Recovers when a later run is within it. */
public class BuildTimeRule extends AbstractDescribableImpl<BuildTimeRule> {

    private boolean enabled = false; // off by default: the right limit depends on the jobs
    private int warningMinutes = 30;
    private int criticalMinutes = 60;

    @DataBoundConstructor
    public BuildTimeRule() {}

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
    public static class DescriptorImpl extends Descriptor<BuildTimeRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Build time";
        }
    }
}
