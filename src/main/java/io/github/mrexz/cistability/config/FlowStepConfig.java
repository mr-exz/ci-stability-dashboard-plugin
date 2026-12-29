package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * One step of a delivery flow: the runs of these jobs (on these branches) that are linked to the previous step's
 * run. The first step starts a chain: its run's start is the chain's start.
 */
public class FlowStepConfig extends AbstractDescribableImpl<FlowStepConfig> {

    public static final String ALL_LINKS = "upstream,parameter,changelog";
    static final Set<String> KINDS = Set.of("upstream", "parameter", "changelog");

    private final String name;
    private final String jobs;
    private String branches;
    private String linkBy = ALL_LINKS;
    private int waitWarningMinutes;
    private String producedKind;
    private String producedLog;

    @DataBoundConstructor
    public FlowStepConfig(String name, String jobs) {
        this.name = Util.fixEmptyAndTrim(name);
        this.jobs = Util.fixEmptyAndTrim(jobs);
    }

    protected Object readResolve() {
        if (linkBy == null) {
            linkBy = ALL_LINKS;
        }
        return this;
    }

    public String getName() {
        return name;
    }

    public String getJobs() {
        return jobs;
    }

    public String getBranches() {
        return branches;
    }

    /** Multibranch: which branches; empty: master|main. Pull requests never take part. */
    @DataBoundSetter
    public void setBranches(String branches) {
        this.branches = Util.fixEmptyAndTrim(branches);
    }

    public String getLinkBy() {
        return linkBy;
    }

    /**
     * How a run of this step is tied to the previous step's run, comma-separated: {@code upstream} (started by
     * it), {@code parameter} (a parameter holds its URL), {@code changelog} (a commit message mentions its URL).
     * Not used by the first step.
     */
    @DataBoundSetter
    public void setLinkBy(String linkBy) {
        String v = Util.fixEmptyAndTrim(linkBy);
        this.linkBy = v == null ? ALL_LINKS : v;
    }

    public int getWaitWarningMinutes() {
        return waitWarningMinutes;
    }

    /**
     * A wait for this step (after the previous step, or in the queue) of this many minutes or more is highlighted
     * in the Lifecycle tab; 0: never.
     */
    @DataBoundSetter
    public void setWaitWarningMinutes(int waitWarningMinutes) {
        this.waitWarningMinutes = Math.max(0, waitWarningMinutes);
    }

    public String getProducedKind() {
        return producedKind;
    }

    /** What the names {@link #setProducedLog} finds are listed as ({@code rpm}, {@code image}); empty: "artifact". */
    @DataBoundSetter
    public void setProducedKind(String producedKind) {
        this.producedKind = Util.fixEmptyAndTrim(producedKind);
    }

    public String getProducedLog() {
        return producedLog;
    }

    /**
     * What a run of this step produced, read from its console log: a regex looked for in each line; the name is
     * its group {@code name}, else its first group, else the whole match. Empty: the log is not read.
     */
    @DataBoundSetter
    public void setProducedLog(String producedLog) {
        this.producedLog = Util.fixEmptyAndTrim(producedLog);
    }

    @NonNull
    public Set<String> linkKinds() {
        Set<String> out = new LinkedHashSet<>();
        Arrays.stream(linkBy.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(KINDS::contains)
                .forEach(out::add);
        return out.isEmpty() ? KINDS : out;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<FlowStepConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Step";
        }

        public FormValidation doCheckJobs(@QueryParameter String value) {
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.error("Which jobs: a regex on the job full name");
            }
            return ViewConfig.checkRegex(value);
        }

        public FormValidation doCheckBranches(@QueryParameter String value) {
            return ViewConfig.checkRegex(value);
        }

        public FormValidation doCheckProducedLog(@QueryParameter String value) {
            return ViewConfig.checkRegex(value);
        }

        public FormValidation doCheckLinkBy(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            for (String k : v.split(",")) {
                if (!KINDS.contains(k.trim().toLowerCase(Locale.ROOT))) {
                    return FormValidation.error("Unknown link '" + k.trim() + "': use upstream, parameter, changelog");
                }
            }
            return FormValidation.ok();
        }
    }
}
