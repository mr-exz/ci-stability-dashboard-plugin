package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Cause;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import io.github.mrexz.cistability.config.FlowConfig;
import io.github.mrexz.cistability.config.FlowStepConfig;
import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.FormEncodingType;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.util.KeyDataPair;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class RunCollectorTest {

    @AfterEach
    void closeStore() {
        // the next test has another JENKINS_HOME
        StatsStore.shutdown();
    }

    @Test
    void recordsTrackedJobsOnly(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        FreeStyleProject promote = j.createFreeStyleProject("promote-component");
        FreeStyleProject other = j.createFreeStyleProject("create-vm");
        j.buildAndAssertSuccess(promote);
        j.buildAndAssertSuccess(other);
        j.waitUntilNoActivity(); // onFinalized runs after the build future completes

        var runs = StatsStore.get().allRuns();
        assertEquals(1, runs.size(), runs.toString());
        assertEquals("promote-component", runs.get(0).project());
        assertEquals("SUCCESS", runs.get(0).result());
    }

    @Test
    void whatABuildProducedIsRecordedWithItsStage(JenkinsRule j) throws Exception {
        TestViews.example();
        WorkflowJob p = j.createProject(WorkflowJob.class, "promote-component");
        p.setDefinition(new CpsFlowDefinition(
                "stage('Publish') {\n"
                        + "  stage('Upload') {\n"
                        + "    ciStabilityProduced kind: 'rpm', names: ['api-1.0-1.x86_64.rpm', 'api-stand-1.0-1.x86_64.rpm'],"
                        + " url: 'https://repo.example/rpm/'\n"
                        + "    ciStabilityProduced kind: 'rpm', name: 'api-1.0-1.x86_64.rpm'\n" // again: once
                        + "  }\n"
                        + "}\n"
                        + "ciStabilityProduced kind: 'image', name: 'os-1.0.img', url: 'javascript:alert(1)'\n"
                        + "ciStabilityProduced kind: 'image'\n" // no name: skipped, the build goes on
                        + "node { writeFile file: 'out/extra.deb', text: 'x'; writeFile file: 'report.xml', text: 'x'\n"
                        + "  archiveArtifacts 'out/extra.deb, report.xml' }\n",
                true));
        var build = j.buildAndAssertSuccess(p);
        j.waitUntilNoActivity();
        j.assertLogContains("CI Stability: produced rpm api-1.0-1.x86_64.rpm, api-stand-1.0-1.x86_64.rpm", build);

        List<StatsStore.ProducedRow> got = StatsStore.get().allProduced();
        assertEquals(4, got.size(), got.toString());
        assertEquals("rpm", got.get(0).kind());
        assertEquals("api-1.0-1.x86_64.rpm", got.get(0).name());
        assertEquals("https://repo.example/rpm/", got.get(0).url());
        assertEquals(List.of("Upload", "Publish"), got.get(0).stages(), "the stages it ran in, innermost first");
        assertEquals("api-stand-1.0-1.x86_64.rpm", got.get(1).name());
        assertEquals("os-1.0.img", got.get(2).name());
        assertEquals(null, got.get(2).url(), "only http(s) links are kept");
        assertEquals(List.of(), got.get(2).stages());
        // an archived package no step named: found by its file name; the report is not a package
        assertEquals("deb", got.get(3).kind());
        assertEquals("extra.deb", got.get(3).name());
        assertEquals("artifact/out/extra.deb", got.get(3).url());
    }

    @Test
    void whatABuildProducedIsReadFromItsLogByTheStepsRegex(JenkinsRule j) throws Exception {
        FlowStepConfig built = new FlowStepConfig("Built", "app-build");
        built.setProducedLog("upload \\S*?(?<name>[^/\\s]+\\.rpm) ->");
        built.setProducedKind("rpm");
        FlowConfig flow = new FlowConfig("Delivery");
        flow.setSteps(List.of(built));
        CiStabilityConfiguration.get().setFlows(List.of(flow));
        WorkflowJob p = j.createProject(WorkflowJob.class, "app-build");
        p.setDefinition(new CpsFlowDefinition(
                "echo '[publish] upload rpmbuild/RPMS/x86_64/app-1.0-7.ab12cd3.x86_64.rpm -> repo/main/'\n"
                        + "echo '[publish] upload rpmbuild/RPMS/x86_64/app-1.0-7.ab12cd3.x86_64.rpm -> repo/latest/'\n"
                        + "echo 'nothing to upload here.rpm'\n",
                true));
        j.buildAndAssertSuccess(p);
        j.waitUntilNoActivity();

        List<StatsStore.ProducedRow> got = StatsStore.get().allProduced();
        assertEquals(1, got.size(), got.toString());
        assertEquals("rpm", got.get(0).kind());
        assertEquals("app-1.0-7.ab12cd3.x86_64.rpm", got.get(0).name());
    }

    @Test
    void pipelineStagesAreRecordedAndShownOnTheJobPage(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        WorkflowJob p = j.createProject(WorkflowJob.class, "promote-component");
        p.setDefinition(new CpsFlowDefinition(
                "stage('Build') { echo 'b' }\n"
                        + "stage('Test') { catchError(buildResult: 'FAILURE', stageResult: 'FAILURE') { error 'x' } }\n",
                true));
        j.buildAndAssertStatus(Result.FAILURE, p);
        j.waitUntilNoActivity();

        List<StatsStore.StageRow> stages = StatsStore.get().stagesOf("promote-component");
        assertEquals(2, stages.size(), stages.toString());
        assertEquals("Build", stages.get(0).name());
        assertEquals("SUCCESS", stages.get(0).status());
        assertEquals("Test", stages.get(1).name());
        assertEquals("FAILED", stages.get(1).status());

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.getOptions().setThrowExceptionOnScriptError(false);
            JSONObject job =
                    JSONObject.fromObject(wc.goTo("ci-stability/job.json?project=promote-component", "application/json")
                            .getWebResponse()
                            .getContentAsString());
            JSONObject all = job.getJSONArray("lanes").getJSONObject(0);
            assertEquals("all", all.getString("key"), "a plain Pipeline job has one lane");
            assertEquals("Build", all.getJSONArray("stages").getJSONObject(0).getString("name"));
            assertEquals(1, all.getJSONArray("runs").size());
            assertTrue(wc.goTo("ci-stability/job?project=promote-component")
                    .asNormalizedText()
                    .contains("CI Stability"));
            wc.assertFails("ci-stability/job.json?project=testbeds/create-vm", 404);
        }
    }

    @Test
    void flowFollowsUpstreamAndParameterLinksAndMetricsExport(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        FlowStepConfig built = new FlowStepConfig("Built", "app-build");
        FlowStepConfig deployed = new FlowStepConfig("Deployed", "deploy");
        deployed.setLinkBy("upstream");
        FlowConfig flow = new FlowConfig("App to prod");
        flow.setSteps(List.of(built, deployed));
        CiStabilityConfiguration.get().setFlows(List.of(flow));

        FreeStyleProject app = j.createFreeStyleProject("app-build");
        FreeStyleProject deploy = j.createFreeStyleProject("deploy");
        deploy.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("SOURCE_URL", "")));
        FreeStyleBuild appRun = j.buildAndAssertSuccess(app);
        // what `build job: 'deploy', parameters: [SOURCE_URL: env.BUILD_URL]` leaves on the downstream run
        j.assertBuildStatusSuccess(deploy.scheduleBuild2(
                0,
                new Cause.UpstreamCause(appRun),
                new ParametersAction(new StringParameterValue("SOURCE_URL", j.getURL() + appRun.getUrl()))));
        j.waitUntilNoActivity();

        List<StatsStore.LinkRow> links = StatsStore.get().allLinks();
        assertEquals(
                List.of(
                        new StatsStore.LinkRow("deploy", 1, "app-build", 1, "upstream"),
                        new StatsStore.LinkRow("deploy", 1, "app-build", 1, "parameter")),
                links);

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            JSONObject model = JSONObject.fromObject(wc.goTo("ci-stability/stats.json", "application/json")
                    .getWebResponse()
                    .getContentAsString());
            JSONObject f = model.getJSONArray("flows").getJSONObject(0);
            assertEquals("App to prod", f.getString("title"));
            assertEquals("delivered", f.getJSONArray("chains").getJSONObject(0).getString("status"));

            String metrics = wc.goTo("ci-stability/metrics", "text/plain")
                    .getWebResponse()
                    .getContentAsString();
            assertTrue(
                    metrics.contains(
                            "ci_stability_flow_chains{flow=\"app-to-prod\",row=\"app-build\",status=\"delivered\"} 1"),
                    metrics);
            assertTrue(
                    metrics.contains(
                            "ci_stability_flow_lead_time_seconds{flow=\"app-to-prod\",row=\"app-build\",step=\"Deployed\""),
                    metrics);
        }
    }

    @Test
    void waitingChainShowsItsQueuedBuild(JenkinsRule j) throws Exception {
        TestViews.example();
        FlowStepConfig built = new FlowStepConfig("Built", "app-build");
        FlowStepConfig deployed = new FlowStepConfig("Deployed", "deploy");
        deployed.setLinkBy("upstream");
        FlowConfig flow = new FlowConfig("App to prod");
        flow.setSteps(List.of(built, deployed));
        CiStabilityConfiguration.get().setFlows(List.of(flow));

        FreeStyleProject app = j.createFreeStyleProject("app-build");
        FreeStyleProject deploy = j.createFreeStyleProject("deploy");
        deploy.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("VERSION", "")));
        FreeStyleBuild first = j.buildAndAssertSuccess(app);
        j.assertBuildStatusSuccess(deploy.scheduleBuild2(
                0,
                new Cause.UpstreamCause(first),
                new ParametersAction(new StringParameterValue("VERSION", "app-1.0.0-1.rpm"))));
        FreeStyleBuild second = j.buildAndAssertSuccess(app);
        j.waitUntilNoActivity();

        j.jenkins.doQuietDown(); // nothing starts: the next deploy stays in the queue
        var queued = deploy.scheduleBuild2(
                0,
                new Cause.UpstreamCause(second),
                new ParametersAction(new StringParameterValue("VERSION", "app-2.0.0-1.rpm")));
        JSONObject model = CiStabilityAction.get().model(System.currentTimeMillis(), DashboardModel.Schedule.of(null));
        JSONObject waiting = model.getJSONArray("flows")
                .getJSONObject(0)
                .getJSONArray("chains")
                .getJSONObject(0); // the newest first
        assertEquals("waiting", waiting.getString("status"));
        JSONObject live = waiting.getJSONObject("live");
        assertEquals("queued", live.getString("state"));
        assertEquals("deploy", live.getString("job"));
        assertEquals(0, live.getInt("ahead"));

        j.jenkins.doCancelQuietDown();
        j.assertBuildStatusSuccess(queued);
        j.waitUntilNoActivity();
        model = CiStabilityAction.get().model(System.currentTimeMillis(), DashboardModel.Schedule.of(null));
        JSONObject done = model.getJSONArray("flows")
                .getJSONObject(0)
                .getJSONArray("chains")
                .getJSONObject(0);
        assertEquals("delivered", done.getString("status"));
        assertTrue(!done.has("live"), "nothing to wait for");
    }

    @Test
    void jobsHiddenFromTheUserAreNotShown(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        j.buildAndAssertSuccess(j.createFreeStyleProject("promote-component"));
        j.waitUntilNoActivity();
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader")); // Overall/Read only: cannot see the job itself

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.login("reader");
            String stats = wc.goTo("ci-stability/stats.json", "application/json")
                    .getWebResponse()
                    .getContentAsString();
            JSONObject model = JSONObject.fromObject(stats);
            for (Object s : model.getJSONArray("sections")) {
                assertTrue(((JSONObject) s).getJSONArray("rows").isEmpty(), stats);
            }
            assertEquals(0, model.getInt("stored_runs"), "not even a count of runs the user cannot see");
            wc.assertFails("ci-stability/job.json?project=promote-component", 404);
        }
    }

    @Test
    void recalculateRestoresRunsFromJenkins(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        FreeStyleProject promote = j.createFreeStyleProject("promote-component");
        j.buildAndAssertSuccess(promote);
        j.buildAndAssertSuccess(promote);
        j.waitUntilNoActivity();
        StatsStore.get().deleteAllRuns();

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            WebRequest post = new WebRequest(new URL(j.getURL(), "ci-stability/rescan"), HttpMethod.POST);
            wc.addCrumb(post);
            wc.getPage(post);
        }
        CiStabilityAction.get().awaitRescan();

        assertEquals(2, StatsStore.get().countRuns());
        var status = CiStabilityAction.get().rescanStatus();
        assertEquals(1, status.getInt("jobs"));
        assertEquals(2, status.getInt("runs"));
    }

    @Test
    void exportIsAConsistentSqliteCopyForAdminsOnly(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        FreeStyleProject promote = j.createFreeStyleProject("promote-component");
        j.buildAndAssertSuccess(promote);
        j.buildAndAssertSuccess(promote);
        j.waitUntilNoActivity();

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader"));

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.login("reader");
            wc.assertFails("ci-stability/export", 403);
        }

        File copy = new File(j.jenkins.getRootDir(), "copy.db");
        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.login("admin");
            Page page = wc.goTo("ci-stability/export", "application/vnd.sqlite3");
            try (InputStream in = page.getWebResponse().getContentAsStream()) {
                Files.copy(in, copy.toPath());
            }
            assertTrue(page.getWebResponse()
                    .getResponseHeaderValue("Content-Disposition")
                    .startsWith("attachment; filename=\"ci-stability-"));
        }
        byte[] head = Arrays.copyOf(Files.readAllBytes(copy.toPath()), 15);
        assertEquals("SQLite format 3", new String(head, StandardCharsets.US_ASCII));

        StatsStore exported = new StatsStore(copy);
        try {
            assertEquals(2, exported.countRuns(), "the export holds the runs, WAL included");
        } finally {
            exported.close();
        }
    }

    @Test
    void importUploadMergesForAdminsOnly(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        FreeStyleProject promote = j.createFreeStyleProject("promote-component");
        j.buildAndAssertSuccess(promote);
        j.buildAndAssertSuccess(promote);
        j.waitUntilNoActivity();
        File export = new File(j.jenkins.getRootDir(), "export.db");
        StatsStore.get().snapshot(export);
        StatsStore.get().deleteAllRuns();

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader"));

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.login("reader");
            wc.setThrowExceptionOnFailingStatusCode(false);
            assertEquals(403, wc.getPage(upload(j, wc, export)).getWebResponse().getStatusCode());
        }
        assertEquals(0, StatsStore.get().countRuns());

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.login("admin");
            wc.getOptions().setThrowExceptionOnScriptError(false);
            wc.getPage(upload(j, wc, export)); // redirects back to the page
        }
        assertEquals(2, StatsStore.get().countRuns());
        var status = CiStabilityAction.get().importStatus();
        assertTrue(status.getString("message").startsWith("Imported 2 runs"), status.toString());
    }

    private static WebRequest upload(JenkinsRule j, JenkinsRule.WebClient wc, File db) throws Exception {
        WebRequest post = new WebRequest(new URL(j.getURL(), "ci-stability/import"), HttpMethod.POST);
        post.setEncodingType(FormEncodingType.MULTIPART);
        post.setRequestParameters(
                List.of(new KeyDataPair("file", db, "export.db", "application/vnd.sqlite3", StandardCharsets.UTF_8)));
        // the crumb of the logged-in user's session (wc.addCrumb would issue one for the test thread's identity)
        JSONObject crumb = JSONObject.fromObject(wc.goTo("crumbIssuer/api/json", "application/json")
                .getWebResponse()
                .getContentAsString());
        post.setAdditionalHeader(crumb.getString("crumbRequestField"), crumb.getString("crumb"));
        return post;
    }

    @Test
    void pageAndJsonRender(JenkinsRule j) throws Exception {
        TestViews.example(); // views come from the configuration
        j.buildAndAssertSuccess(j.createFreeStyleProject("promote-component"));
        j.waitUntilNoActivity();

        try (JenkinsRule.WebClient wc = j.createWebClient()) {
            wc.getOptions().setThrowExceptionOnScriptError(false); // echarts in HtmlUnit is not the point here
            assertTrue(wc.goTo("ci-stability/").asNormalizedText().contains("CI Stability"));
            Page json = wc.goTo("ci-stability/stats.json", "application/json");
            String body = json.getWebResponse().getContentAsString();
            assertTrue(body.contains("\"image-validation\""), body);
            assertTrue(body.contains("\"label\":\"promote-component\""), body);
            wc.assertFails("ci-stability/anything-else", 404);
        }
    }
}
