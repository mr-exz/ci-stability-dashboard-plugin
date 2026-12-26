package io.github.mrexz.cistability.config;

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
 * The Report tab (JCasC {@code ciStability: report:}): which delivery flows it covers and the thresholds of its
 * findings, the "needs attention" items written from the numbers. Without this block the tab covers every flow
 * with these defaults.
 */
public class ReportConfig extends AbstractDescribableImpl<ReportConfig> {

    public static final int DEFAULT_PASS_WARNING = 80;
    public static final int DEFAULT_PASS_CRITICAL = 50;
    public static final int DEFAULT_MIN_RUNS = 5;
    public static final int DEFAULT_STREAK = 3;
    public static final int DEFAULT_NEVER_DELIVERED = 3;
    public static final int DEFAULT_UNEXPLAINED = 30;
    public static final int DEFAULT_FALLING = 3;

    @CheckForNull
    private String flows;

    private int passWarningPercent = DEFAULT_PASS_WARNING;
    private int passCriticalPercent = DEFAULT_PASS_CRITICAL;
    private int minRuns = DEFAULT_MIN_RUNS;
    private int streak = DEFAULT_STREAK;
    private int neverDelivered = DEFAULT_NEVER_DELIVERED;
    private int unexplainedPercent = DEFAULT_UNEXPLAINED;
    private int fallingPeriods = DEFAULT_FALLING;

    @DataBoundConstructor
    public ReportConfig() {}

    /** Regex on the flow id; empty: every flow. */
    @CheckForNull
    public String getFlows() {
        return flows;
    }

    @DataBoundSetter
    public void setFlows(String flows) {
        this.flows = Util.fixEmptyAndTrim(flows);
    }

    /** Whether the report covers this flow; every flow when the filter is empty or not a valid regex. */
    public boolean covers(@NonNull String flowId) {
        String f = flows;
        if (f == null) {
            return true;
        }
        try {
            return Pattern.compile(f).matcher(flowId).matches();
        } catch (PatternSyntaxException e) {
            return true;
        }
    }

    /** A step (or the whole flow) passing less than this share of its runs is a warning. */
    public int getPassWarningPercent() {
        return passWarningPercent;
    }

    @DataBoundSetter
    public void setPassWarningPercent(int v) {
        this.passWarningPercent = clamp(v, 0, 100);
    }

    /** ...and less than this share is critical. */
    public int getPassCriticalPercent() {
        return passCriticalPercent;
    }

    @DataBoundSetter
    public void setPassCriticalPercent(int v) {
        this.passCriticalPercent = clamp(v, 0, 100);
    }

    /** Fewer runs than this in the period: no pass rate finding (too few to judge). */
    public int getMinRuns() {
        return minRuns;
    }

    @DataBoundSetter
    public void setMinRuns(int v) {
        this.minRuns = Math.max(1, v);
    }

    /** This many failed attempts in a row of one component is a warning; 0: off. */
    public int getStreak() {
        return streak;
    }

    @DataBoundSetter
    public void setStreak(int v) {
        this.streak = Math.max(0, v);
    }

    /** A component with at least this many changes and none delivered is critical; 0: off. */
    public int getNeverDelivered() {
        return neverDelivered;
    }

    @DataBoundSetter
    public void setNeverDelivered(int v) {
        this.neverDelivered = Math.max(0, v);
    }

    /** A step whose failures show no failed stage at least this often (percent) is a warning; 0: off. */
    public int getUnexplainedPercent() {
        return unexplainedPercent;
    }

    @DataBoundSetter
    public void setUnexplainedPercent(int v) {
        this.unexplainedPercent = clamp(v, 0, 100);
    }

    /** The delivery rate falling this many periods (chart columns) in a row is a warning; 0 or 1: off. */
    public int getFallingPeriods() {
        return fallingPeriods;
    }

    @DataBoundSetter
    public void setFallingPeriods(int v) {
        this.fallingPeriods = Math.max(0, v);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<ReportConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Report";
        }

        public FormValidation doCheckFlows(@QueryParameter String value) {
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.ok();
            }
            try {
                Pattern.compile(value.trim());
                return FormValidation.ok();
            } catch (PatternSyntaxException e) {
                return FormValidation.error("Not a valid regex: " + e.getDescription());
            }
        }

        public FormValidation doCheckPassCriticalPercent(
                @QueryParameter int value, @QueryParameter int passWarningPercent) {
            return value > passWarningPercent
                    ? FormValidation.warning("Higher than the warning level: every low pass rate is critical")
                    : FormValidation.ok();
        }
    }
}
