package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * A view of the dashboard: a set of jobs (one row each), how their branch runs split into lanes, the alert
 * rules with their thresholds, and where the alerts go.
 */
public class ViewConfig extends AbstractDescribableImpl<ViewConfig> {

    private final String name;
    private final String jobs;
    private List<LaneConfig> lanes = new ArrayList<>();
    private AlertsConfig alerts = new AlertsConfig();
    private List<NotifyTarget> notify = new ArrayList<>();

    /**
     * @param name shown on the page; its lower-case slug is the view id
     * @param jobs full-match regex on the full name of a multibranch project or a plain job; a
     *     {@code (?<name>...)} group gives the row label
     */
    @DataBoundConstructor
    public ViewConfig(String name, String jobs) {
        this.name = Util.fixEmptyAndTrim(name);
        this.jobs = Util.fixEmptyAndTrim(jobs);
    }

    protected Object readResolve() {
        if (lanes == null) {
            lanes = new ArrayList<>();
        }
        if (alerts == null) {
            alerts = new AlertsConfig();
        }
        if (notify == null) {
            notify = new ArrayList<>();
        }
        return this;
    }

    public String getName() {
        return name;
    }

    public String getJobs() {
        return jobs;
    }

    /** Empty: the default lanes Main / Release / PR / Dev. */
    @NonNull
    public List<LaneConfig> getLanes() {
        return lanes;
    }

    @DataBoundSetter
    public void setLanes(List<LaneConfig> lanes) {
        this.lanes = lanes == null ? new ArrayList<>() : new ArrayList<>(lanes);
    }

    @NonNull
    public AlertsConfig getAlerts() {
        return alerts;
    }

    @DataBoundSetter
    public void setAlerts(AlertsConfig alerts) {
        this.alerts = alerts == null ? new AlertsConfig() : alerts;
    }

    @NonNull
    public List<NotifyTarget> getNotify() {
        return notify;
    }

    @DataBoundSetter
    public void setNotify(List<NotifyTarget> notify) {
        this.notify = notify == null ? new ArrayList<>() : new ArrayList<>(notify);
    }

    static FormValidation checkRegex(String value) {
        String v = Util.fixEmptyAndTrim(value);
        if (v == null) {
            return FormValidation.ok();
        }
        try {
            Pattern.compile(v);
            return FormValidation.ok();
        } catch (PatternSyntaxException e) {
            return FormValidation.error("Not a valid regular expression: " + e.getDescription());
        }
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<ViewConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "View";
        }

        public FormValidation doCheckName(@QueryParameter String value) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error("A view needs a name")
                    : FormValidation.ok();
        }

        public FormValidation doCheckJobs(@QueryParameter String value) {
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.error(
                        "Which jobs: a regex on the job full name, e.g. components/(?<name>.+)-build");
            }
            return checkRegex(value);
        }
    }
}
