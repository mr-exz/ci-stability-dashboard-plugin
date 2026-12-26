package io.github.mrexz.cistability.alert;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * Alert rule "Long running": a build still running (or one of its stages, {@code stage}) is past the limit. Checked
 * every minute on the running builds, so it alerts while the build is stuck, not after. Recovers when the stage or
 * the build ends; the message says how long it took.
 */
public class LongRunningRule extends AbstractDescribableImpl<LongRunningRule> {

    private boolean enabled = false; // off by default: the right limit depends on the jobs
    private String stage;
    private int warningMinutes = 30;
    private int criticalMinutes = 60;

    @DataBoundConstructor
    public LongRunningRule() {}

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** A regex on the stage name (whole name); null: the whole build. */
    @CheckForNull
    public String getStage() {
        return stage;
    }

    @DataBoundSetter
    public void setStage(String stage) {
        this.stage = Util.fixEmptyAndTrim(stage);
    }

    /** The stage pattern; null for the whole build. A broken regex matches the name as it is written. */
    @CheckForNull
    public Pattern stagePattern() {
        String s = stage;
        if (s == null) {
            return null;
        }
        try {
            return Pattern.compile(s);
        } catch (PatternSyntaxException e) {
            return Pattern.compile(Pattern.quote(s));
        }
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
    public static class DescriptorImpl extends Descriptor<LongRunningRule> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Long running";
        }

        public FormValidation doCheckStage(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            try {
                Pattern.compile(v);
                return FormValidation.ok();
            } catch (PatternSyntaxException e) {
                return FormValidation.warning("Not a valid regex, matched as plain text: " + e.getDescription());
            }
        }
    }
}
