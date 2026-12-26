package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import io.github.mrexz.cistability.alert.QueueLengthRule;
import io.github.mrexz.cistability.alert.QueueWaitRule;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * Alerts on the Jenkins build queue (JCasC {@code ciStability: queue:}): too many builds waiting, or a build waiting
 * too long. Checked every minute; a message goes to {@link #getNotify()} when the level changes, as for the other
 * alerts.
 */
public class QueueAlerts extends AbstractDescribableImpl<QueueAlerts> {

    private QueueLengthRule length = new QueueLengthRule();
    private QueueWaitRule wait = new QueueWaitRule();

    @CheckForNull
    private String jobs;

    @CheckForNull
    private String ignoreJobs;

    /** Which waits count: agent (ready, no free agent), blocked (held by design); comma-separated. */
    private String reasons = DEFAULT_REASONS;

    public static final String DEFAULT_REASONS = "agent";

    private List<NotifyTarget> notify = new ArrayList<>();

    @DataBoundConstructor
    public QueueAlerts() {}

    protected Object readResolve() {
        if (length == null) {
            length = new QueueLengthRule();
        }
        if (wait == null) {
            wait = new QueueWaitRule();
        }
        if (notify == null) {
            notify = new ArrayList<>();
        }
        if (reasons == null) {
            reasons = DEFAULT_REASONS;
        }
        return this;
    }

    @NonNull
    public QueueLengthRule getLength() {
        return length;
    }

    @DataBoundSetter
    public void setLength(QueueLengthRule length) {
        this.length = length == null ? new QueueLengthRule() : length;
    }

    @NonNull
    public QueueWaitRule getWait() {
        return wait;
    }

    @DataBoundSetter
    public void setWait(QueueWaitRule wait) {
        this.wait = wait == null ? new QueueWaitRule() : wait;
    }

    /** Regex on the job full name of a queued build; empty: every queued item. */
    @CheckForNull
    public String getJobs() {
        return jobs;
    }

    @DataBoundSetter
    public void setJobs(String jobs) {
        this.jobs = Util.fixEmptyAndTrim(jobs);
    }

    /** Regex on the job full name: left out of the Queue tab and the queue alerts (less noise). */
    @CheckForNull
    public String getIgnoreJobs() {
        return ignoreJobs;
    }

    @DataBoundSetter
    public void setIgnoreJobs(String ignoreJobs) {
        this.ignoreJobs = Util.fixEmptyAndTrim(ignoreJobs);
    }

    /** The ignored jobs; null when none (or not a valid regex). */
    @CheckForNull
    public Pattern ignorePattern() {
        String j = ignoreJobs;
        if (j == null) {
            return null;
        }
        try {
            return Pattern.compile(j);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    /** Whether a queued item of this job counts: matches {@link #getJobs()}, not {@link #getIgnoreJobs()}. */
    public boolean counts(@NonNull String job) {
        Pattern in = jobsPattern();
        Pattern out = ignorePattern();
        return (in == null || in.matcher(job).matches())
                && (out == null || !out.matcher(job).matches());
    }

    @NonNull
    public String getReasons() {
        return reasons;
    }

    @DataBoundSetter
    public void setReasons(String reasons) {
        String r = Util.fixEmptyAndTrim(reasons);
        this.reasons = r == null ? DEFAULT_REASONS : r;
    }

    /** The reasons that count, in lower case; agent when none is valid. */
    @NonNull
    public Set<String> reasonSet() {
        Set<String> out = new LinkedHashSet<>();
        for (String r : reasons.split(",")) {
            String k = r.trim().toLowerCase(Locale.ROOT);
            if (k.equals("agent") || k.equals("blocked")) {
                out.add(k);
            }
        }
        if (out.isEmpty()) {
            out.add("agent");
        }
        return out;
    }

    /** The jobs filter; null when there is none, or it is not a valid regex (then everything counts). */
    @CheckForNull
    public Pattern jobsPattern() {
        String j = jobs;
        if (j == null) {
            return null;
        }
        try {
            return Pattern.compile(j);
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    @NonNull
    public List<NotifyTarget> getNotify() {
        return notify;
    }

    @DataBoundSetter
    public void setNotify(List<NotifyTarget> notify) {
        this.notify = notify == null ? new ArrayList<>() : new ArrayList<>(notify);
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<QueueAlerts> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Build queue alerts";
        }

        public FormValidation doCheckReasons(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            for (String r : v.split(",")) {
                String k = r.trim().toLowerCase(Locale.ROOT);
                if (!k.equals("agent") && !k.equals("blocked")) {
                    return FormValidation.error("Unknown reason '" + r.trim() + "': agent, blocked");
                }
            }
            return FormValidation.ok();
        }

        public FormValidation doCheckIgnoreJobs(@QueryParameter String value) {
            return doCheckJobs(value);
        }

        public FormValidation doCheckJobs(@QueryParameter String value) {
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
    }
}
