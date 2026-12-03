package io.github.mrexz.cistability.config;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.security.ACL;
import hudson.util.ListBoxModel;
import java.util.List;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * Pull requests from Bitbucket Server / Data Center, for the delivery flows: when a pull request was opened and
 * merged, its commits, the merge commit and the Jira issues it is linked to.
 *
 * <p>The repository, server and credentials of a tracked multibranch project are those of its own Bitbucket
 * branch source; {@link #getCredentialsId()} only overrides the credentials (e.g. a read-only token).
 */
public class BitbucketSource extends AbstractDescribableImpl<BitbucketSource> {

    static final int DEFAULT_LOOKBACK_DAYS = 365;
    static final int DEFAULT_REFRESH_MINUTES = 15;

    private String credentialsId;
    private int lookbackDays = DEFAULT_LOOKBACK_DAYS;
    private int refreshMinutes = DEFAULT_REFRESH_MINUTES;

    @DataBoundConstructor
    public BitbucketSource() {}

    @CheckForNull
    public String getCredentialsId() {
        return credentialsId;
    }

    /** Empty: the credentials of each project's Bitbucket branch source. */
    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public int getLookbackDays() {
        return lookbackDays;
    }

    /** How far back pull requests are read (by creation); older ones already stored are kept. */
    @DataBoundSetter
    public void setLookbackDays(int lookbackDays) {
        this.lookbackDays = lookbackDays > 0 ? lookbackDays : DEFAULT_LOOKBACK_DAYS;
    }

    public int getRefreshMinutes() {
        return refreshMinutes;
    }

    /** How often the pull requests are read again. */
    @DataBoundSetter
    public void setRefreshMinutes(int refreshMinutes) {
        this.refreshMinutes = refreshMinutes > 0 ? refreshMinutes : DEFAULT_REFRESH_MINUTES;
    }

    protected Object readResolve() {
        if (lookbackDays <= 0) {
            lookbackDays = DEFAULT_LOOKBACK_DAYS;
        }
        if (refreshMinutes <= 0) {
            refreshMinutes = DEFAULT_REFRESH_MINUTES;
        }
        return this;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<BitbucketSource> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Bitbucket pull requests";
        }

        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            return credentialItems(credentialsId);
        }
    }

    /** Username with password or Secret text credentials, for the admin only. */
    @NonNull
    static ListBoxModel credentialItems(@CheckForNull String current) {
        if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
            return new StandardListBoxModel().includeCurrentValue(Util.fixNull(current));
        }
        return new StandardListBoxModel()
                .includeEmptyValue()
                .includeMatchingAs(
                        ACL.SYSTEM2,
                        Jenkins.get(),
                        StandardCredentials.class,
                        List.of(),
                        CredentialsMatchers.anyOf(
                                CredentialsMatchers.instanceOf(StringCredentials.class),
                                CredentialsMatchers.instanceOf(StandardUsernamePasswordCredentials.class)))
                .includeCurrentValue(Util.fixNull(current));
    }
}
