package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mrexz.cistability.config.ViewConfig;
import io.github.mrexz.cistability.notify.MattermostNotifier;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** docs/example-casc.yml (copied to test resources, literal URL) applied through JCasC. */
@WithJenkins
class ConfigurationAsCodeTest {

    @Test
    void theExampleConfiguresConnectionsAndViews(JenkinsRule j) throws Exception {
        String yaml = Objects.requireNonNull(getClass().getResource("casc.yml")).toExternalForm();
        ConfigurationAsCode.get().configure(yaml);

        CiStabilityConfiguration c = CiStabilityConfiguration.get();
        MattermostNotifier mm = assertInstanceOf(MattermostNotifier.class, c.connection("acme-mattermost"));
        assertEquals("https://mattermost.example.com", mm.getUrl());
        assertEquals("ci-bot-mattermost", mm.getCredentialsId());
        assertEquals("acme", mm.getTeam());
        assertEquals("ci-notifications", mm.getChannel());
        io.github.mrexz.cistability.notify.HttpNotifier relay =
                assertInstanceOf(io.github.mrexz.cistability.notify.HttpNotifier.class, c.connection("relay"));
        assertEquals("https://relay.example.com/v1/team/{team}/channel/{channel}", relay.getUrl());
        assertEquals("relay-userpass", relay.getCredentialsId());
        assertEquals("text", relay.getTextField());

        List<ViewConfig> views = c.getViews();
        assertEquals(3, views.size());
        ViewConfig comp = views.get(0);
        assertEquals("Components", comp.getName());
        assertEquals(4, comp.getLanes().size());
        assertTrue(comp.getLanes().get(2).isPullRequests());
        assertEquals("main,release", comp.getAlerts().getLanes());
        assertEquals(3, comp.getAlerts().getRedStreak().getCritical());
        assertEquals("ci-notifications", comp.getNotify().get(0).getChannel());
        assertNull(views.get(1).getNotify().get(0).getChannel(), "no channel: the connection's default");
        assertFalse(views.get(2).getAlerts().getFlakiness().isEnabled());
        assertTrue(comp.getAlerts().getBuildTime().isEnabled());
        assertEquals(30, comp.getAlerts().getBuildTime().getWarningMinutes());
        assertFalse(views.get(1).getAlerts().getBuildTime().isEnabled(), "off unless configured");
        assertFalse(comp.getAlerts().getLongRunning().isEnabled(), "off unless configured");
        assertTrue(views.get(2).getAlerts().getLongRunning().isEnabled());
        assertEquals(
                "Create environment", views.get(2).getAlerts().getLongRunning().getStage());
        assertEquals(30, views.get(2).getAlerts().getLongRunning().getWarningMinutes());

        // the runtime views
        List<Section> sections = c.sections();
        assertEquals(
                List.of("components", "image-build", "image-validation"),
                sections.stream().map(Section::id).toList());
        Section.Match m = Section.match(sections, "components/billing-build", "release/1.0", false);
        assertEquals("billing", m.row());
        assertEquals("release", m.lane().key());
        assertEquals(1, sections.get(0).targets().size());

        List<Flow> flows = c.flows();
        assertEquals(2, flows.size());
        assertEquals(List.of(), flows.get(0).except());
        assertEquals(List.of(flows.get(0)), flows.get(1).except(), "the image's own changes: not the promoted ones");
        assertEquals(
                List.of("Merged & built", "Verified", "Published"),
                flows.get(0).steps().stream().map(Flow.Step::name).toList());
        assertEquals(java.util.Set.of("changelog"), flows.get(0).steps().get(2).linkBy());
        assertEquals("Pull request", flows.get(0).pullRequestTitle());
        assertEquals(120 * 60_000L, flows.get(0).steps().get(1).waitWarningMs(), "a long wait for the step");
        assertEquals(0, flows.get(0).steps().get(2).waitWarningMs(), "none unless the step says so");
        assertEquals("rpm", flows.get(0).steps().get(0).producedKind());
        assertTrue(flows.get(0)
                .steps()
                .get(0)
                .producedLog()
                .matcher("upload a/b/api-1.rpm -> repo")
                .find());
        assertEquals(null, flows.get(0).steps().get(1).producedLog(), "no regex: the log is not read");
        assertTrue(flows.get(0).leadTime().isEnabled());
        assertEquals(240, flows.get(0).leadTime().getCriticalMinutes());
        assertEquals("ci-notifications", flows.get(0).targets().get(0).getChannel());
        assertTrue(flows.get(0).passes("UNSTABLE"), "passed: SUCCESS, UNSTABLE");
        assertTrue(flows.get(0).passes("SUCCESS"));
        assertFalse(flows.get(0).passes("FAILURE"));
        assertEquals("failed", flows.get(0).results().meaning("ABORTED"), "failed: FAILURE, ABORTED");
        assertTrue(flows.get(0).ignores("NOT_BUILT"));
        List<Flow.Tier> pyramid = flows.get(0).pyramid();
        assertEquals(2, pyramid.size());
        Flow.Box prBuild = pyramid.get(0).boxes().get(0);
        assertEquals(0, prBuild.step(), "the step by its name");
        assertTrue(prBuild.takes("Tests"));
        assertFalse(prBuild.takes("Integration Tests"), "the whole stage name");
        assertEquals(1, pyramid.get(0).boxes().get(1).step());
        assertFalse(pyramid.get(0).boxes().get(1).takes("Build image"), "no stages: the whole run");
        assertTrue(pyramid.get(1).planned());
        assertEquals(-1, pyramid.get(1).boxes().get(0).step(), "nothing behind a planned box");
        assertTrue(c.tracks("promote-component"));

        // pull requests and tasks
        assertEquals(365, c.getBitbucket().getLookbackDays());
        assertEquals(15, c.getBitbucket().getRefreshMinutes());
        assertNull(c.getBitbucket().getCredentialsId(), "the projects' own credentials");
        assertEquals("https://jira.example.com", c.getJira().getUrl());
        assertEquals("jira-token", c.getJira().getCredentialsId());
        assertTrue(c.getJira().keyRegex().matcher("fix ACME-12 now").find());
        assertFalse(c.getJira().keyRegex().matcher("UTF-8").find());
        assertEquals(10, c.getQueue().getLength().getWarning());
        assertEquals(30, c.getQueue().getLength().getCritical());
        assertEquals(5, c.getQueue().getWait().getWarningMinutes());
        assertEquals(15, c.getQueue().getWait().getCriticalMinutes());
        assertNull(c.getQueue().getJobs());
        assertEquals(java.util.Set.of("agent"), c.getQueue().reasonSet());
        assertEquals("acme-mattermost", c.getQueue().getNotify().get(0).getConnection());

        // the tabs: one renamed, two moved to the front, the rest in the default order
        net.sf.json.JSONArray tabs = io.github.mrexz.cistability.config.TabsConfig.json(c.getTabs());
        assertEquals(8, tabs.size());
        assertEquals("builds", tabs.getJSONObject(0).getString("key"), "jobs: the page it is");
        assertEquals("Jobs", tabs.getJSONObject(0).getString("label"));
        assertEquals("history", tabs.getJSONObject(1).getString("key"));
        assertEquals("stats", tabs.getJSONObject(2).getString("key"));
        assertEquals("Report", tabs.getJSONObject(3).getString("label"), "the summary, renamed");
        assertEquals(
                "Lifecycle",
                io.github.mrexz.cistability.config.TabsConfig.json(null)
                        .getJSONObject(0)
                        .getString("label"),
                "without the block: the defaults");

        // the Report tab
        assertTrue(c.getReport().covers("component-to-image"));
        assertEquals(80, c.reportSettings().getPassWarningPercent());
        assertEquals(50, c.reportSettings().getPassCriticalPercent());
        assertEquals(30, c.reportSettings().getUnexplainedPercent());
        assertEquals(3, c.reportSettings().getFallingPeriods());
    }

    @Test
    void aViewWithABrokenRegexIsSkipped(JenkinsRule j) {
        CiStabilityConfiguration c = CiStabilityConfiguration.get();
        c.setViews(
                List.of(new ViewConfig("Broken", "components/(unclosed"), new ViewConfig("Fine", "promote-component")));
        assertEquals(List.of("fine"), c.sections().stream().map(Section::id).toList());
    }

    @Test
    void exportThenImportRoundTrips(JenkinsRule j) throws Exception {
        String yaml = Objects.requireNonNull(getClass().getResource("casc.yml")).toExternalForm();
        ConfigurationAsCode.get().configure(yaml);
        String exported = CascYaml.export();
        assertTrue(exported.startsWith("unclassified:"), exported);
        assertTrue(exported.contains("ciStability:"), exported);
        assertTrue(
                exported.contains("name: \"Component to image\"") || exported.contains("name: Component to image"),
                exported);
        assertFalse(exported.contains("location:"), "only this plugin's block: " + exported);

        CiStabilityConfiguration c = CiStabilityConfiguration.get();
        c.setViews(List.of(new ViewConfig("Leftover", "x")));
        c.setFlows(List.of());
        CascYaml.apply(exported);
        assertEquals(3, c.getViews().size(), "replaced, not merged");
        assertEquals("Components", c.getViews().get(0).getName());
        assertEquals(2, c.getFlows().size());
        assertTrue(c.getFlows().get(1).isSkipRunsOfOtherFlows(), "the option travels with the export");
        assertEquals(exported, CascYaml.export(), "stable");
    }

    @Test
    void importReplacesAndAcceptsTheBareBlock(JenkinsRule j) throws Exception {
        CiStabilityConfiguration c = CiStabilityConfiguration.get();
        c.setViews(List.of(new ViewConfig("Old", "old")));
        CascYaml.apply("ciStability:\n  views:\n  - name: \"New\"\n    jobs: \"new-.*\"\n");
        assertEquals(
                List.of("New"), c.getViews().stream().map(ViewConfig::getName).toList());
        assertTrue(c.getFlows().isEmpty());
    }

    @Test
    void importRejectsOtherSettingsAndKeepsTheOldOnError(JenkinsRule j) throws Exception {
        CiStabilityConfiguration c = CiStabilityConfiguration.get();
        c.setViews(List.of(new ViewConfig("Keep", "keep")));
        assertThrows(
                IllegalArgumentException.class,
                () -> CascYaml.apply("jenkins:\n  systemMessage: hi\nunclassified:\n  ciStability: {}\n"));
        assertThrows(
                IllegalArgumentException.class,
                () -> CascYaml.apply("unclassified:\n  location:\n    url: http://x/\n"));
        assertThrows(Exception.class, () -> CascYaml.apply("ciStability:\n  views:\n  - nope: 1\n"));
        assertEquals(
                List.of("Keep"), c.getViews().stream().map(ViewConfig::getName).toList(), "restored");
    }
}
