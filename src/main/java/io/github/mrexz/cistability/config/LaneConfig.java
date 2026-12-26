package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * A lane rule of a view: which branch runs of a multibranch project form the lane. Rules are tried in order,
 * the first match wins. A pull-request rule takes every pull request; a branch rule the branches whose name
 * matches {@code branches} (a full-match regex on the real branch name, e.g. {@code release/.*}).
 */
public class LaneConfig extends AbstractDescribableImpl<LaneConfig> {

    private final String name;
    private String branches;
    private boolean pullRequests;

    @DataBoundConstructor
    public LaneConfig(String name) {
        this.name = Util.fixEmptyAndTrim(name);
    }

    public String getName() {
        return name;
    }

    public String getBranches() {
        return branches;
    }

    @DataBoundSetter
    public void setBranches(String branches) {
        this.branches = Util.fixEmptyAndTrim(branches);
    }

    public boolean isPullRequests() {
        return pullRequests;
    }

    @DataBoundSetter
    public void setPullRequests(boolean pullRequests) {
        this.pullRequests = pullRequests;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<LaneConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Lane";
        }

        public FormValidation doCheckName(@QueryParameter String value) {
            return Util.fixEmptyAndTrim(value) == null
                    ? FormValidation.error("A lane needs a name")
                    : FormValidation.ok();
        }

        public FormValidation doCheckBranches(@QueryParameter String value) {
            return ViewConfig.checkRegex(value);
        }
    }
}
