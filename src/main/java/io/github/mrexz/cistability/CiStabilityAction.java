package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.Job;
import hudson.model.RootAction;
import hudson.model.Run;
import hudson.security.ACL;
import hudson.security.ACLContext;
import jakarta.servlet.ServletException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.GET;

/**
 * The dashboard: {@code /ci-stability/} (page), {@code /ci-stability/stats.json} (its model) and
 * {@code POST /ci-stability/rescan} (recalculate from the runs Jenkins holds now).
 *
 * <p>Reading needs Overall/Read; recalculating needs Administer. Requests only read the store.
 */
@Extension
public class CiStabilityAction implements RootAction {

    private static final Logger LOGGER = Logger.getLogger(CiStabilityAction.class.getName());

    // --- recalculation state (one at a time) ---
    private volatile boolean rescanRunning;
    private volatile long rescanStartedMs;
    private volatile long rescanFinishedMs;
    private volatile int rescanJobs;
    private volatile int rescanRuns;

    @CheckForNull
    private volatile String rescanError;

    @CheckForNull
    private Future<?> rescanFuture;

    // --- last import (shown on the page) ---
    @CheckForNull
    private String importMessage;

    private boolean importError;
    private long importMs;

    @NonNull
    public static CiStabilityAction get() {
        return ExtensionList.lookupSingleton(CiStabilityAction.class);
    }

    @Override
    @CheckForNull
    public String getIconFileName() {
        return Jenkins.get().hasPermission(Jenkins.READ) ? "symbol-stats-chart-outline plugin-ionicons-api" : null;
    }

    @Override
    @NonNull
    public String getDisplayName() {
        return "CI Stability";
    }

    @Override
    @NonNull
    public String getUrlName() {
        return "ci-stability";
    }

    /** For index.jelly. */
    public boolean isAdmin() {
        return Jenkins.get().hasPermission(Jenkins.ADMINISTER);
    }

    /** For index.jelly. */
    public boolean isRescanRunning() {
        return rescanRunning;
    }

    /** {@code /ci-stability/stats.json}; every other unknown sub-path is 404. */
    public void doDynamic(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, SQLException {
        String path = req.getRestOfPath();
        JSONObject out;
        if ("/stats.json".equals(path)) {
            Jenkins.get().checkPermission(Jenkins.READ);
            out = model(System.currentTimeMillis(), DashboardModel.Schedule.of(req.getParameter("schedule")));
        } else if ("/metrics".equals(path)) {
            Jenkins.get().checkPermission(Jenkins.READ);
            rsp.setContentType(PrometheusExporter.CONTENT_TYPE);
            rsp.setHeader("Cache-Control", "no-store");
            rsp.getWriter().write(metrics(System.currentTimeMillis()));
            return;
        } else if ("/job.json".equals(path)) {
            Jenkins.get().checkPermission(Jenkins.READ);
            String project = req.getParameter("project");
            out = project == null || !visible(project)
                    ? null
                    : jobModel(
                            project,
                            System.currentTimeMillis(),
                            DashboardModel.Schedule.of(req.getParameter("schedule")));
            if (out == null) {
                rsp.sendError(404, "no such tracked job");
                return;
            }
        } else if ("/log.json".equals(path)) {
            Jenkins.get().checkPermission(Jenkins.READ);
            out = logExcerpt(req.getParameter("job"), req.getParameter("number"));
            if (out == null) {
                rsp.sendError(404, "no such build");
                return;
            }
        } else {
            rsp.sendError(404);
            return;
        }
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-store");
        rsp.getWriter().write(out.toString());
    }

    /** Per job full name, how long each of its builds in the Jenkins queue has waited so far. */
    @NonNull
    static Map<String, List<Long>> queuedNow(long nowMs) {
        Map<String, List<Long>> out = new HashMap<>();
        for (hudson.model.Queue.Item item : Jenkins.get().getQueue().getItems()) {
            if (item.task instanceof Job<?, ?> job) {
                out.computeIfAbsent(job.getFullName(), k -> new ArrayList<>())
                        .add(Math.max(0, nowMs - item.getInQueueSince()));
            }
        }
        return out;
    }

    /**
     * The part of a build's console log that says why it failed; null when the job or the build is gone, or the
     * viewer may not read the job (Jenkins then does not return it).
     */
    @CheckForNull
    static JSONObject logExcerpt(@CheckForNull String job, @CheckForNull String number) throws IOException {
        if (job == null || number == null) {
            return null;
        }
        int n;
        try {
            n = Integer.parseInt(number);
        } catch (NumberFormatException e) {
            return null;
        }
        Job<?, ?> j = Jenkins.get().getItemByFullName(job, Job.class);
        Run<?, ?> run = j == null ? null : j.getBuildByNumber(n);
        if (run == null) {
            return null;
        }
        return LogExcerpt.pick(run.getLog(LogExcerpt.TAIL));
    }

    /**
     * The URL of a job for the Queue tab's longest waits: root-relative, "" for something that is not a job (it
     * keeps no link), null when the viewer may not see it.
     */
    @CheckForNull
    static String visibleJobUrl(@NonNull String fullName) {
        Jenkins j = Jenkins.get();
        hudson.model.Item item = j.getItemByFullName(fullName);
        if (item == null) {
            // gone, or not readable by this viewer; administrators still see the name
            return j.hasPermission(Jenkins.ADMINISTER) ? "" : null;
        }
        return item instanceof Job<?, ?> ? j.getRootUrlFromRequest() + item.getUrl() : "";
    }

    /**
     * Whether the current user may see the stored runs of {@code project}: they can read the Jenkins job, or —
     * for a job that no longer exists — they are an administrator. Keeps job names out of sight of users the
     * job is hidden from.
     */
    static boolean visible(@NonNull String project) {
        Jenkins j = Jenkins.get();
        // getItemByFullName returns null when the job is missing or not readable by the current user
        return j.getItemByFullName(project) != null || j.hasPermission(Jenkins.ADMINISTER);
    }

    @CheckForNull
    JSONObject jobModel(@NonNull String project, long nowMs, @NonNull DashboardModel.Schedule schedule)
            throws SQLException {
        StatsStore store = StatsStore.get();
        JSONObject model = JobModel.compute(
                project, store.runsOf(project), store.stagesOf(project), Section.configured(), nowMs, schedule);
        if (model != null) {
            markKept(model);
            // Pipeline Graph View: a run's stages and their logs at <run>/pipeline-overview/
            var graph = Jenkins.get().getPlugin("pipeline-graph-view");
            model.put("stage_page", graph != null && graph.getWrapper().isActive() ? "pipeline-overview/" : "");
        }
        return model;
    }

    /**
     * Sets {@code kept} on every listed run: whether Jenkins still has the build (its job exists and the number is
     * not below the job's oldest build; builds are discarded oldest first). Deleted builds are shown without a
     * link.
     */
    static void markKept(@NonNull JSONObject model) {
        Map<String, Integer> oldest = new HashMap<>();
        JSONArray lanes = model.optJSONArray("lanes");
        if (lanes == null) {
            return;
        }
        for (int i = 0; i < lanes.size(); i++) {
            JSONArray runs = lanes.getJSONObject(i).optJSONArray("runs");
            if (runs == null) {
                continue;
            }
            for (int k = 0; k < runs.size(); k++) {
                JSONObject r = runs.getJSONObject(k);
                int first = oldest.computeIfAbsent(r.getString("job"), CiStabilityAction::oldestBuild);
                r.put("kept", first > 0 && r.getInt("number") >= first);
            }
        }
    }

    /** The number of the oldest build Jenkins keeps of a job; 0 when the job or all its builds are gone. */
    private static int oldestBuild(@NonNull String job) {
        Job<?, ?> j = Jenkins.get().getItemByFullName(job, Job.class);
        if (j == null) {
            return 0;
        }
        Run<?, ?> first = j.getFirstBuild();
        return first == null ? 0 : first.getNumber();
    }

    /** The Prometheus exposition, over the runs (and alerts) the current user may see. */
    @NonNull
    String metrics(long nowMs) throws SQLException {
        StatsStore store = StatsStore.get();
        Map<String, Boolean> seen = new HashMap<>();
        List<StatsStore.RunRow> runs = new ArrayList<>();
        for (StatsStore.RunRow r : store.allRuns()) {
            if (seen.computeIfAbsent(r.project(), CiStabilityAction::visible)) {
                runs.add(r);
            }
        }
        List<StatsStore.AlertState> alerts = new ArrayList<>();
        for (StatsStore.AlertState a : store.alerts().values()) {
            if (a.project().isEmpty() || seen.computeIfAbsent(a.project(), CiStabilityAction::visible)) {
                alerts.add(a);
            }
        }
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        return PrometheusExporter.render(
                runs, store.allStages(), store.allLinks(), alerts, cfg.sections(), cfg.flows(), nowMs);
    }

    @NonNull
    JSONObject model(long nowMs, @NonNull DashboardModel.Schedule schedule) throws SQLException {
        StatsStore store = StatsStore.get();
        Map<String, Boolean> seen = new HashMap<>();
        List<StatsStore.RunRow> runs = new ArrayList<>();
        for (StatsStore.RunRow r : store.allRuns()) {
            if (seen.computeIfAbsent(r.project(), CiStabilityAction::visible)) {
                runs.add(r);
            }
        }
        JSONObject model = DashboardModel.compute(runs, Section.configured(), nowMs, schedule);
        model.put("stored_runs", runs.size()); // the runs this user may see, not the whole store
        model.put(
                "tabs",
                io.github.mrexz.cistability.config.TabsConfig.json(
                        CiStabilityConfiguration.get().getTabs()));
        model.put("rescan", rescanStatus());
        model.put("import", importStatus());
        JSONArray alerts = new JSONArray();
        List<String> activeKeys = new ArrayList<>();
        for (StatsStore.AlertState a : store.alerts().values()) {
            // the build queue alerts (no project) are for everyone who sees the dashboard, like Jenkins' queue
            if (!a.project().isEmpty() && !seen.computeIfAbsent(a.project(), CiStabilityAction::visible)) {
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("key", a.key());
            activeKeys.add(a.key());
            o.put("level", a.level());
            o.put("rule", AlertEngine.ruleTitle(a.rule()));
            o.put("view", a.view());
            o.put("row", a.row());
            o.put("lane", a.laneName());
            o.put("project", a.project());
            o.put("value", a.value());
            o.put("detail", a.detail());
            o.put("since_ms", a.sinceMs());
            alerts.add(o);
        }
        model.put("alerts", alerts);
        model.put(
                "alert_history",
                AlertsModel.compute(
                        store,
                        activeKeys,
                        schedule,
                        nowMs,
                        project -> seen.computeIfAbsent(project, CiStabilityAction::visible)));
        // delivery flows over the runs this user may see: a chain through a hidden job stops there
        // with Bitbucket: the pull requests (and their issues) of the projects this user may see
        FeatureModel.Data features = null;
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        if (cfg.getBitbucket() != null) {
            List<StatsStore.PullRequestRow> prs = new ArrayList<>();
            for (StatsStore.PullRequestRow pr : store.allPullRequests()) {
                if (seen.computeIfAbsent(pr.project(), CiStabilityAction::visible)) {
                    prs.add(pr);
                }
            }
            features = new FeatureModel.Data(prs, store.allIssues(), store.allRunCommits(), cfg.getJira() != null);
        }
        List<StatsStore.LinkRow> links = store.allLinks();
        JSONArray flows = FlowModel.compute(runs, links, cfg.flows(), nowMs, schedule, features);
        List<StatsStore.StageRow> stages = cfg.flows().isEmpty() ? List.of() : store.allStages();
        FlowModel.attachStages(flows, stages); // the History tab: the stages of each recent chain's runs
        if (!cfg.flows().isEmpty()) {
            FlowModel.attachProduced(flows, store.allProduced()); // and what each of them produced
        }
        // what the waiting chains wait for now: their next step's build in the Jenkins queue, or running
        List<Flow.Step> awaited = LiveRuns.awaited(flows, cfg.flows());
        if (!awaited.isEmpty()) {
            java.util.Set<String> jobs = new java.util.HashSet<>();
            runs.forEach(r -> jobs.add(r.job()));
            LiveRuns.attach(flows, cfg.flows(), LiveRuns.snapshot(awaited, jobs));
        }
        // the pull requests a chain went through after its first step (the image's, a deployment's)
        ChainPulls.attach(flows, runs, links, features == null ? List.of() : features.pullRequests());
        model.put("flows", flows);
        // the Report tab: the same chains, with every attempt and its first failed stage
        JSONArray report = cfg.flows().isEmpty()
                ? new JSONArray()
                : ReportModel.compute(runs, stages, links, cfg.flows(), nowMs, schedule, cfg.reportSettings());
        if (!report.isEmpty()) {
            // the Statistics tab: how long the builds of each step's jobs queue, and what queues for them now
            DashboardModel.Window w = schedule.window(nowMs);
            ReportModel.attachQueues(
                    report,
                    cfg.flows(),
                    store.queueWaits(w.from(), w.to()),
                    store.queueWaits(w.prevFrom(), w.prevTo()),
                    queuedNow(nowMs));
        }
        model.put("report", report);
        model.put("sources", PullRequestSync.get().status());
        model.put(
                "queue", QueueModel.compute(store, schedule, nowMs, cfg.getQueue(), CiStabilityAction::visibleJobUrl));
        if (isAdmin()) {
            model.put("log", ActivityLog.json());
        }
        return model;
    }

    @NonNull
    JSONObject rescanStatus() {
        JSONObject o = new JSONObject();
        o.put("running", rescanRunning);
        o.put("started_ms", rescanStartedMs == 0 ? JSONNull.getInstance() : (Object) rescanStartedMs);
        o.put("finished_ms", rescanFinishedMs == 0 ? JSONNull.getInstance() : (Object) rescanFinishedMs);
        o.put("jobs", rescanJobs);
        o.put("runs", rescanRuns);
        String err = rescanError;
        o.put("error", err == null ? JSONNull.getInstance() : err);
        return o;
    }

    /**
     * The "Export database" button: a consistent snapshot of the store as a SQLite file, to load into a local
     * development Jenkins ({@code make import DB=...}).
     */
    @GET
    public void doExport(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException, SQLException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        StatsStore store = StatsStore.get();
        File dir = store.getDbFile().getParentFile();
        Files.createDirectories(dir.toPath());
        // in the store directory, not /tmp: same disk, and VACUUM INTO accepts an existing empty file
        Path tmp = Files.createTempFile(dir.toPath(), "export-", ".db");
        try {
            store.snapshot(tmp.toFile());
            String name =
                    "ci-stability-" + LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE) + ".db";
            rsp.setContentType("application/vnd.sqlite3");
            rsp.setHeader("Content-Disposition", "attachment; filename=\"" + name + "\"");
            rsp.setHeader("Cache-Control", "no-store");
            rsp.setContentLengthLong(Files.size(tmp));
            try (OutputStream out = rsp.getOutputStream()) {
                Files.copy(tmp, out);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * The "Import database" form: merge an exported store (multipart field {@code file}) into this one; see
     * {@link StatsStore#importFrom}. The outcome is shown on the page.
     */
    @RequirePOST
    public HttpResponse doImport(StaplerRequest2 req) throws IOException, ServletException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        var item = req.getFileItem2("file");
        if (item == null || item.getSize() == 0) {
            setImportStatus("Import failed: no file was uploaded.", true);
            return HttpResponses.redirectToDot();
        }
        StatsStore store = StatsStore.get();
        Path dir = store.getDbFile().getParentFile().toPath();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "import-", ".db");
        try {
            try (InputStream in = item.getInputStream()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            int n = store.importFrom(tmp.toFile());
            setImportStatus("Imported " + n + " runs from " + item.getName() + ".", false);
            AlertService.get().evaluateSoon();
            LOGGER.log(Level.INFO, "CI stability: imported {0} runs from {1}", new Object[] {n, item.getName()});
        } catch (SQLException e) {
            setImportStatus("Import of " + item.getName() + " failed: " + e.getMessage(), true);
            LOGGER.log(Level.WARNING, "CI stability: import failed", e);
        } finally {
            Files.deleteIfExists(tmp);
            item.delete();
        }
        return HttpResponses.redirectToDot();
    }

    /** Whether the configuration-as-code plugin is active: the YAML export/import buttons need it. */
    public boolean isCasc() {
        var p = Jenkins.get().getPlugin("configuration-as-code");
        return p != null && p.getWrapper().isActive();
    }

    /** "Export configuration": this plugin's configuration as JCasC YAML ({@code unclassified: ciStability:}). */
    @GET
    public void doConfigExport(StaplerRequest2 req, StaplerResponse2 rsp) throws Exception {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (!isCasc()) {
            rsp.sendError(404, "The configuration-as-code plugin is not installed.");
            return;
        }
        byte[] body = CascYaml.export().getBytes(StandardCharsets.UTF_8);
        rsp.setContentType("application/yaml; charset=utf-8");
        rsp.setHeader("Content-Disposition", "attachment; filename=\"ci-stability.yml\"");
        rsp.setHeader("Cache-Control", "no-store");
        rsp.setContentLengthLong(body.length);
        try (OutputStream out = rsp.getOutputStream()) {
            out.write(body);
        }
    }

    /**
     * "Import configuration": a YAML file (multipart {@code file}) or pasted text ({@code yaml}) replaces this
     * plugin's configuration, saved as the System form would.
     */
    @RequirePOST
    public HttpResponse doConfigImport(StaplerRequest2 req) throws IOException, ServletException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (!isCasc()) {
            setImportStatus("Configuration import needs the configuration-as-code plugin.", true);
            return HttpResponses.redirectToDot();
        }
        String yaml = null;
        String from = "the pasted text";
        var item = req.getFileItem2("file");
        if (item != null && item.getSize() > 0) {
            try (InputStream in = item.getInputStream()) {
                yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            from = item.getName();
            item.delete();
        } else {
            String text = req.getParameter("yaml");
            if (text != null && !text.isBlank()) {
                yaml = text;
            }
        }
        if (yaml == null) {
            setImportStatus("Configuration import failed: no file and no text.", true);
            return HttpResponses.redirectToDot();
        }
        try {
            CascYaml.apply(yaml);
            CiStabilityConfiguration c = CiStabilityConfiguration.get();
            setImportStatus(
                    "Configuration imported from " + from + ": " + c.getViews().size() + " views, "
                            + c.getFlows().size() + " flows, "
                            + c.getConnections().size() + " connections.",
                    false);
            AlertService.get().evaluateSoon();
            LOGGER.log(Level.INFO, "CI stability: configuration imported from {0}", from);
        } catch (Exception e) {
            setImportStatus("Configuration import from " + from + " failed (nothing changed): " + e.getMessage(), true);
            LOGGER.log(Level.WARNING, "CI stability: configuration import failed", e);
        }
        return HttpResponses.redirectToDot();
    }

    private synchronized void setImportStatus(@NonNull String message, boolean error) {
        if (error) {
            ActivityLog.error("import", message);
        } else {
            ActivityLog.info("import", message);
        }
        importMessage = message;
        importError = error;
        importMs = System.currentTimeMillis();
    }

    @NonNull
    synchronized JSONObject importStatus() {
        JSONObject o = new JSONObject();
        o.put("message", importMessage == null ? JSONNull.getInstance() : importMessage);
        o.put("error", importError);
        o.put("at_ms", importMs == 0 ? JSONNull.getInstance() : (Object) importMs);
        return o;
    }

    /**
     * Rebuild store (Recalculate ▾): the store file is put aside (kept as stats-before-rebuild-*.db), a new one is
     * created, then filled again: Recalculate reads the runs Jenkins keeps, the pull requests are read again after
     * it, and the alerts are checked (silently the first time). Not while a recalculation runs.
     */
    @RequirePOST
    public HttpResponse doRebuild() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        synchronized (this) {
            if (rescanRunning) {
                setImportStatus("Rebuild not started: a recalculation is running; try again when it is done", true);
                return HttpResponses.redirectToDot();
            }
            try {
                File kept = StatsStore.get().rebuild(System.currentTimeMillis());
                ActivityLog.warning("store", "rebuilt: the previous file is kept as " + kept);
                setImportStatus(
                        "Store rebuilt: recalculating from Jenkins, then reading pull requests. The previous file is kept"
                                + " as " + kept.getName() + " (Import can merge its history back)",
                        false);
            } catch (SQLException | IOException e) {
                LOGGER.log(Level.WARNING, "CI stability: rebuild failed", e);
                setImportStatus(ActivityLog.withCause("Rebuild failed", e), true);
                return HttpResponses.redirectToDot();
            }
            startRescan();
        }
        return HttpResponses.redirectToDot();
    }

    /** The "Recalculate" button. */
    @RequirePOST
    public HttpResponse doRescan() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        startRescan();
        return HttpResponses.redirectToDot();
    }

    /**
     * Re-read every finished run Jenkins holds now of every tracked job and write it to the store, replacing
     * the stored row of the same run. Rows of runs Jenkins already discarded are kept. Returns false when a
     * recalculation is already running.
     */
    synchronized boolean startRescan() {
        if (rescanRunning) {
            return false;
        }
        rescanRunning = true;
        rescanStartedMs = System.currentTimeMillis();
        rescanFinishedMs = 0;
        rescanJobs = 0;
        rescanRuns = 0;
        rescanError = null;
        rescanFuture = Timer.get().submit(this::rescan);
        return true;
    }

    /** Tests: wait for the running recalculation. */
    void awaitRescan() throws Exception {
        Future<?> f;
        synchronized (this) {
            f = rescanFuture;
        }
        if (f != null) {
            f.get();
        }
    }

    private void rescan() {
        LOGGER.info("CI stability: recalculation started");
        ActivityLog.info("recalculation", "started");
        long started = System.currentTimeMillis();
        int skipped = 0;
        int jobs = 0;
        int runs = 0;
        try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
            StatsStore store = StatsStore.get();
            for (Job<?, ?> job : Jenkins.get().allItems(Job.class)) {
                if (!RunExtractor.tracked(job, CiStabilityConfiguration.get()::tracks)) {
                    continue;
                }
                List<StatsStore.Recorded> rows = new ArrayList<>();
                for (Run<?, ?> run : job.getBuilds()) {
                    try {
                        StatsStore.Recorded rec = RunExtractor.extract(run, CiStabilityConfiguration.get()::tracks);
                        if (rec != null) {
                            rows.add(rec);
                        }
                    } catch (RuntimeException e) { // one unreadable run must not stop the recalculation
                        LOGGER.log(Level.FINE, "CI stability: skipping " + run.getExternalizableId(), e);
                        if (skipped++ == 0) {
                            ActivityLog.warning(
                                    "recalculation",
                                    ActivityLog.withCause("skipped unreadable run " + run.getExternalizableId(), e));
                        }
                    }
                }
                store.record(rows);
                jobs++;
                runs += rows.size();
                // progress for the page; only this thread writes them
                rescanJobs = jobs;
                rescanRuns = runs;
            }
            LOGGER.log(Level.INFO, "CI stability: recalculation done, {0} jobs, {1} runs", new Object[] {jobs, runs});
            ActivityLog.info(
                    "recalculation",
                    "done: " + jobs + " jobs, " + runs + " runs in "
                            + (System.currentTimeMillis() - started) / 1000 + " s"
                            + (skipped > 0 ? ", " + skipped + " unreadable runs skipped" : ""));
        } catch (SQLException | RuntimeException e) {
            rescanError = e.toString();
            LOGGER.log(Level.WARNING, "CI stability: recalculation failed", e);
            ActivityLog.error(
                    "recalculation", ActivityLog.withCause("failed after " + jobs + " jobs, " + runs + " runs", e));
        } finally {
            rescanFinishedMs = System.currentTimeMillis();
            AlertService.get().evaluateSoon();
            PullRequestSync.get().requestSync();
            rescanRunning = false;
        }
    }
}
