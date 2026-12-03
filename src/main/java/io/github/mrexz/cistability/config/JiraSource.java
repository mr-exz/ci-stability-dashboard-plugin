package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * Jira issues (tasks) of the pull requests: when each was created, its summary, type and status. A pull
 * request's issues are those Bitbucket links to it; without such links, the issue keys in its branch name, title
 * and commit messages ({@link #getKeyPattern()}).
 */
public class JiraSource extends AbstractDescribableImpl<JiraSource> {

    public static final String DEFAULT_KEY_PATTERN = "\\b[A-Z][A-Z0-9_]+-[1-9][0-9]*\\b";

    private final String url;
    private String credentialsId;
    private String keyPattern = DEFAULT_KEY_PATTERN;

    /**
     * @param url the Jira base URL, e.g. {@code https://jira.example.com}
     */
    @DataBoundConstructor
    public JiraSource(String url) {
        String u = Util.fixEmptyAndTrim(url);
        this.url = u == null ? null : u.replaceAll("/+$", "");
    }

    public String getUrl() {
        return url;
    }

    @CheckForNull
    public String getCredentialsId() {
        return credentialsId;
    }

    /** Username with password (Basic) or Secret text (a personal access token, Bearer). */
    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    @NonNull
    public String getKeyPattern() {
        return keyPattern;
    }

    /** The issue key regex for branch names, titles and commit messages, e.g. {@code \b(OBJECT|TDC)-\d+\b}. */
    @DataBoundSetter
    public void setKeyPattern(String keyPattern) {
        String v = Util.fixEmptyAndTrim(keyPattern);
        this.keyPattern = v == null ? DEFAULT_KEY_PATTERN : v;
    }

    /** The key regex; the default one when the configured one does not compile. */
    @NonNull
    public Pattern keyRegex() {
        try {
            return Pattern.compile(keyPattern);
        } catch (PatternSyntaxException e) {
            return Pattern.compile(DEFAULT_KEY_PATTERN);
        }
    }

    protected Object readResolve() {
        if (keyPattern == null) {
            keyPattern = DEFAULT_KEY_PATTERN;
        }
        return this;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<JiraSource> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Jira issues";
        }

        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            return BitbucketSource.credentialItems(credentialsId);
        }

        public FormValidation doCheckUrl(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.error("The Jira base URL");
            }
            if (!v.startsWith("https://") && !v.startsWith("http://")) {
                return FormValidation.error("An http:// or https:// URL");
            }
            return FormValidation.ok();
        }

        public FormValidation doCheckKeyPattern(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            try {
                Pattern.compile(v);
                return FormValidation.ok();
            } catch (PatternSyntaxException e) {
                return FormValidation.error("Not a valid regex: " + e.getDescription());
            }
        }
    }
}
