package io.github.mrexz.cistability.config;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * The tabs of the dashboard (JCasC {@code ciStability: tabs:}): what each is called and their order. Without
 * this block, or for a tab left empty: the default names, in the default order. A tab that has nothing to show
 * (no delivery flow, no pull requests, not an administrator) is left out whatever is set here.
 */
public class TabsConfig extends AbstractDescribableImpl<TabsConfig> {

    /** A tab: its name here and in {@code order}, the page of the dashboard it is, its default label. */
    public enum Tab {
        LIFECYCLE("lifecycle", "history", "Lifecycle"),
        STATISTICS("statistics", "stats", "Statistics"),
        SUMMARY("summary", "report", "Summary"),
        JOBS("jobs", "builds", "Jobs"),
        PULL_REQUESTS("pullRequests", "prs", "Pull requests"),
        QUEUE("queue", "queue", "Queue"),
        ALERTS("alerts", "alerts", "Alerts"),
        ACTIVITY("activity", "log", "Activity");

        private final String key;
        private final String page;
        private final String label;

        Tab(String key, String page, String label) {
            this.key = key;
            this.page = page;
            this.label = label;
        }

        public String key() {
            return key;
        }

        /** The id of the page in the dashboard's model and script. */
        public String page() {
            return page;
        }

        public String defaultLabel() {
            return label;
        }

        @CheckForNull
        static Tab of(@NonNull String key) {
            String k = key.trim().toLowerCase(Locale.ROOT);
            for (Tab t : values()) {
                if (t.key.toLowerCase(Locale.ROOT).equals(k)) {
                    return t;
                }
            }
            return null;
        }
    }

    private String lifecycle;
    private String statistics;
    private String summary;
    private String jobs;
    private String pullRequests;
    private String queue;
    private String alerts;
    private String activity;
    private String order;

    @DataBoundConstructor
    public TabsConfig() {}

    public String getLifecycle() {
        return lifecycle;
    }

    @DataBoundSetter
    public void setLifecycle(String lifecycle) {
        this.lifecycle = Util.fixEmptyAndTrim(lifecycle);
    }

    public String getStatistics() {
        return statistics;
    }

    @DataBoundSetter
    public void setStatistics(String statistics) {
        this.statistics = Util.fixEmptyAndTrim(statistics);
    }

    public String getSummary() {
        return summary;
    }

    @DataBoundSetter
    public void setSummary(String summary) {
        this.summary = Util.fixEmptyAndTrim(summary);
    }

    public String getJobs() {
        return jobs;
    }

    @DataBoundSetter
    public void setJobs(String jobs) {
        this.jobs = Util.fixEmptyAndTrim(jobs);
    }

    public String getPullRequests() {
        return pullRequests;
    }

    @DataBoundSetter
    public void setPullRequests(String pullRequests) {
        this.pullRequests = Util.fixEmptyAndTrim(pullRequests);
    }

    public String getQueue() {
        return queue;
    }

    @DataBoundSetter
    public void setQueue(String queue) {
        this.queue = Util.fixEmptyAndTrim(queue);
    }

    public String getAlerts() {
        return alerts;
    }

    @DataBoundSetter
    public void setAlerts(String alerts) {
        this.alerts = Util.fixEmptyAndTrim(alerts);
    }

    public String getActivity() {
        return activity;
    }

    @DataBoundSetter
    public void setActivity(String activity) {
        this.activity = Util.fixEmptyAndTrim(activity);
    }

    public String getOrder() {
        return order;
    }

    /**
     * The tabs left to right, comma-separated by their names here ({@code lifecycle, statistics, summary, jobs,
     * pullRequests, queue, alerts, activity}); the ones not named follow in the default order.
     */
    @DataBoundSetter
    public void setOrder(String order) {
        this.order = Util.fixEmptyAndTrim(order);
    }

    @CheckForNull
    private String label(@NonNull Tab t) {
        return switch (t) {
            case LIFECYCLE -> lifecycle;
            case STATISTICS -> statistics;
            case SUMMARY -> summary;
            case JOBS -> jobs;
            case PULL_REQUESTS -> pullRequests;
            case QUEUE -> queue;
            case ALERTS -> alerts;
            case ACTIVITY -> activity;
        };
    }

    /** The tabs in their order, each with its label. */
    @NonNull
    public Map<Tab, String> tabs() {
        List<Tab> sequence = new ArrayList<>();
        if (order != null) {
            for (String k : order.split(",")) {
                Tab t = Tab.of(k);
                if (t != null && !sequence.contains(t)) {
                    sequence.add(t);
                }
            }
        }
        for (Tab t : Tab.values()) {
            if (!sequence.contains(t)) {
                sequence.add(t);
            }
        }
        Map<Tab, String> out = new LinkedHashMap<>();
        for (Tab t : sequence) {
            String l = label(t);
            out.put(t, l != null ? l : t.defaultLabel());
        }
        return out;
    }

    /** For the dashboard: {@code [{key: <page>, label}]} in order; {@code cfg} null: the defaults. */
    @NonNull
    public static JSONArray json(@CheckForNull TabsConfig cfg) {
        JSONArray out = new JSONArray();
        for (Map.Entry<Tab, String> e :
                (cfg != null ? cfg : new TabsConfig()).tabs().entrySet()) {
            JSONObject o = new JSONObject();
            o.put("key", e.getKey().page());
            o.put("label", e.getValue());
            out.add(o);
        }
        return out;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<TabsConfig> {
        @NonNull
        @Override
        public String getDisplayName() {
            return "Tabs";
        }

        public FormValidation doCheckOrder(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.ok();
            }
            for (String k : v.split(",")) {
                if (Tab.of(k) == null) {
                    return FormValidation.error("Unknown tab '" + k.trim()
                            + "': use lifecycle, statistics, summary, jobs, pullRequests, queue, alerts, activity");
                }
            }
            return FormValidation.ok();
        }
    }
}
