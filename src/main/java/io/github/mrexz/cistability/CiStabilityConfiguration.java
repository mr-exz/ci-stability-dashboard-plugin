package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.Descriptor;
import io.github.mrexz.cistability.config.BitbucketSource;
import io.github.mrexz.cistability.config.FlowConfig;
import io.github.mrexz.cistability.config.FlowStepConfig;
import io.github.mrexz.cistability.config.JiraSource;
import io.github.mrexz.cistability.config.LaneConfig;
import io.github.mrexz.cistability.config.PyramidBoxConfig;
import io.github.mrexz.cistability.config.PyramidTierConfig;
import io.github.mrexz.cistability.config.QueueAlerts;
import io.github.mrexz.cistability.config.ReportConfig;
import io.github.mrexz.cistability.config.TabsConfig;
import io.github.mrexz.cistability.config.ViewConfig;
import io.github.mrexz.cistability.notify.Notifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import jenkins.model.GlobalConfiguration;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * Global configuration (Manage Jenkins → System, or JCasC {@code unclassified: ciStability:}): the chat
 * connections, and the views — which jobs, how their runs split into lanes, which alert rules with which
 * thresholds, and where each view's alerts go. See {@code docs/example-casc.yml} for a full example.
 */
@Extension
@Symbol("ciStability")
public class CiStabilityConfiguration extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(CiStabilityConfiguration.class.getName());

    private List<Notifier> connections = new ArrayList<>();
    private List<ViewConfig> views = new ArrayList<>();
    private List<FlowConfig> flows = new ArrayList<>();
    private BitbucketSource bitbucket;
    private JiraSource jira;
    private QueueAlerts queue;
    private ReportConfig report;
    private TabsConfig tabs;

    /** The views as the runtime model; rebuilt on change. */
    @CheckForNull
    private transient volatile List<Section> sections;

    @CheckForNull
    private transient volatile List<Flow> flowModels;

    public CiStabilityConfiguration() {
        load();
    }

    @NonNull
    public static CiStabilityConfiguration get() {
        return ExtensionList.lookupSingleton(CiStabilityConfiguration.class);
    }

    protected Object readResolve() {
        if (connections == null) {
            connections = new ArrayList<>();
        }
        if (views == null) {
            views = new ArrayList<>();
        }
        if (flows == null) {
            flows = new ArrayList<>();
        }
        return this;
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws Descriptor.FormException {
        // a form without connections or views has no such key: binding alone would keep the old lists
        connections = new ArrayList<>();
        views = new ArrayList<>();
        flows = new ArrayList<>();
        bitbucket = null; // an unchecked optional block sends no key
        jira = null;
        queue = null;
        report = null;
        tabs = null;
        req.bindJSON(this, json);
        changed();
        return true;
    }

    private void changed() {
        sections = null;
        flowModels = null;
        save();
    }

    @NonNull
    public List<Notifier> getConnections() {
        return connections;
    }

    @DataBoundSetter
    public void setConnections(List<Notifier> connections) {
        this.connections = connections == null ? new ArrayList<>() : new ArrayList<>(connections);
        changed();
    }

    @CheckForNull
    public Notifier connection(@NonNull String id) {
        for (Notifier n : connections) {
            if (id.equals(n.getId())) {
                return n;
            }
        }
        return null;
    }

    @NonNull
    public List<ViewConfig> getViews() {
        return views;
    }

    @DataBoundSetter
    public void setViews(List<ViewConfig> views) {
        this.views = views == null ? new ArrayList<>() : new ArrayList<>(views);
        changed();
    }

    @NonNull
    public List<FlowConfig> getFlows() {
        return flows;
    }

    @DataBoundSetter
    public void setFlows(List<FlowConfig> flows) {
        this.flows = flows == null ? new ArrayList<>() : new ArrayList<>(flows);
        changed();
    }

    /** Pull requests from Bitbucket; null: not read. */
    @CheckForNull
    public BitbucketSource getBitbucket() {
        return bitbucket;
    }

    @DataBoundSetter
    public void setBitbucket(BitbucketSource bitbucket) {
        this.bitbucket = bitbucket;
        changed();
    }

    /** Issues from Jira; null: not read (issue keys are still shown). */
    @CheckForNull
    public JiraSource getJira() {
        return jira;
    }

    @DataBoundSetter
    public void setJira(JiraSource jira) {
        this.jira = jira != null && jira.getUrl() != null ? jira : null;
        changed();
    }

    /** Alerts on the build queue (length, wait); null: off. */
    @CheckForNull
    public QueueAlerts getQueue() {
        return queue;
    }

    @DataBoundSetter
    public void setQueue(QueueAlerts queue) {
        this.queue = queue;
        changed();
    }

    /** The Report tab's flows and thresholds; null: every flow, default thresholds. */
    @CheckForNull
    public ReportConfig getReport() {
        return report;
    }

    @DataBoundSetter
    public void setReport(ReportConfig report) {
        this.report = report;
        changed();
    }

    /** What the dashboard's tabs are called and their order; null: the defaults. */
    @CheckForNull
    public TabsConfig getTabs() {
        return tabs;
    }

    @DataBoundSetter
    public void setTabs(TabsConfig tabs) {
        this.tabs = tabs;
        changed();
    }

    /** {@link #getReport()}, or the defaults. */
    @NonNull
    public ReportConfig reportSettings() {
        ReportConfig r = report;
        return r != null ? r : new ReportConfig();
    }

    /** Whether runs of this project are recorded: a view or a delivery flow step takes it. */
    public boolean tracks(@NonNull String project) {
        return Section.of(sections(), project) != null || flows().stream().anyMatch(f -> f.tracks(project));
    }

    /** The configured flows as the runtime model. A flow with a broken regex is skipped (and logged). */
    @NonNull
    public List<Flow> flows() {
        List<Flow> f = flowModels;
        if (f == null) {
            f = buildFlows(flows);
            flowModels = f;
        }
        return f;
    }

    /**
     * The flow's pyramid; a box naming a step the flow does not have keeps its place with nothing behind it (and
     * a line in the Log tab). A bad stage regex is a {@link PatternSyntaxException}: the flow is skipped.
     */
    @NonNull
    private static List<Flow.Tier> buildPyramid(@NonNull FlowConfig fc, @NonNull List<Flow.Step> steps) {
        List<Flow.Tier> out = new ArrayList<>();
        for (PyramidTierConfig tc : fc.getPyramid()) {
            List<Flow.Box> boxes = new ArrayList<>();
            for (PyramidBoxConfig bc : tc.getBoxes()) {
                if (bc.getName() == null) {
                    continue;
                }
                int step = -1;
                for (int k = 0; k < steps.size() && bc.getStep() != null; k++) {
                    if (steps.get(k).name().equalsIgnoreCase(bc.getStep())) {
                        step = k;
                    }
                }
                if (step < 0 && bc.getStep() != null) {
                    ActivityLog.warning(
                            "configuration",
                            "flow '" + fc.getName() + "', pyramid box '" + bc.getName() + "': no step '" + bc.getStep()
                                    + "'");
                }
                boxes.add(new Flow.Box(
                        bc.getName(),
                        step,
                        step < 0 || bc.getStages() == null ? null : Pattern.compile(bc.getStages()),
                        bc.isParallel()));
            }
            if (!boxes.isEmpty()) {
                out.add(new Flow.Tier(tc.getTitle() == null ? "" : tc.getTitle(), tc.isPlanned(), boxes));
            }
        }
        return out;
    }

    @NonNull
    static List<Flow> buildFlows(@NonNull List<FlowConfig> flows) {
        List<Flow> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> ownRunsOnly = new HashSet<>(); // the ids of the flows that skip the runs of the other flows
        for (FlowConfig fc : flows) {
            if (fc.getName() == null) {
                continue;
            }
            try {
                List<Flow.Step> steps = new ArrayList<>();
                for (FlowStepConfig sc : fc.getSteps()) {
                    if (sc.getJobs() == null) {
                        continue;
                    }
                    steps.add(new Flow.Step(
                            sc.getName() == null ? sc.getJobs() : sc.getName(),
                            Pattern.compile(sc.getJobs()),
                            sc.getBranches() == null ? null : Pattern.compile(sc.getBranches()),
                            sc.linkKinds(),
                            sc.getWaitWarningMinutes() * 60_000L,
                            sc.getProducedLog() == null ? null : Pattern.compile(sc.getProducedLog()),
                            sc.getProducedKind()));
                }
                if (steps.isEmpty()) {
                    // one step is enough: with pull requests, a feature goes task -> PR -> merged & built
                    LOGGER.log(Level.WARNING, "CI stability: flow ''{0}'' needs a step", fc.getName());
                    ActivityLog.warning("configuration", "flow '" + fc.getName() + "' skipped: it has no step");
                    continue;
                }
                String id = slug(fc.getName());
                while (!ids.add(id)) {
                    id = id + "-2";
                }
                out.add(new Flow(
                        id,
                        fc.getName(),
                        steps,
                        fc.getLeadTime(),
                        List.copyOf(fc.getNotify()),
                        buildPyramid(fc, steps),
                        fc.results(),
                        fc.getPullRequestTitle()));
                if (fc.isSkipRunsOfOtherFlows()) {
                    ownRunsOnly.add(id);
                }
            } catch (PatternSyntaxException e) {
                LOGGER.log(Level.WARNING, "CI stability: flow ''{0}'' skipped, bad regex: {1}", new Object[] {
                    fc.getName(), e.getMessage()
                });
                ActivityLog.warning(
                        "configuration", "flow '" + fc.getName() + "' skipped, bad regex: " + e.getMessage());
            }
        }
        if (!ownRunsOnly.isEmpty()) {
            // the flows a run can belong to first: the ones that take every run of their first step
            List<Flow> others =
                    out.stream().filter(f -> !ownRunsOnly.contains(f.id())).toList();
            out.replaceAll(f -> ownRunsOnly.contains(f.id()) ? f.except(others) : f);
        }
        return out;
    }

    /** The configured views as the runtime model. A view with a broken regex is skipped (and logged). */
    @NonNull
    public List<Section> sections() {
        List<Section> s = sections;
        if (s == null) {
            s = build(views);
            sections = s;
        }
        return s;
    }

    @NonNull
    static List<Section> build(@NonNull List<ViewConfig> views) {
        List<Section> out = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (ViewConfig v : views) {
            if (v.getName() == null || v.getJobs() == null) {
                continue;
            }
            try {
                List<Section.Lane> lanes = new ArrayList<>();
                for (LaneConfig l : v.getLanes()) {
                    if (l.getName() == null) {
                        continue;
                    }
                    lanes.add(new Section.Lane(
                            slug(l.getName()),
                            l.getName(),
                            l.isPullRequests() || l.getBranches() == null ? null : Pattern.compile(l.getBranches()),
                            l.isPullRequests()));
                }
                String id = slug(v.getName());
                while (!ids.add(id)) {
                    id = id + "-2"; // two views with the same name: keep both
                }
                out.add(new Section(
                        id,
                        v.getName(),
                        Pattern.compile(v.getJobs()),
                        lanes.isEmpty() ? Section.DEFAULT_LANES : lanes,
                        AlertEngine.Settings.of(v.getAlerts()),
                        v.getNotify()));
            } catch (PatternSyntaxException e) {
                LOGGER.log(Level.WARNING, "CI stability: view ''{0}'' skipped, bad regex: {1}", new Object[] {
                    v.getName(), e.getMessage()
                });
                ActivityLog.warning(
                        "configuration", "view '" + v.getName() + "' skipped, bad regex: " + e.getMessage());
            }
        }
        return out;
    }

    static String slug(@NonNull String name) {
        String s = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return s.isEmpty() ? "view" : s;
    }

    @NonNull
    @Override
    public String getDisplayName() {
        return "CI Stability";
    }
}
