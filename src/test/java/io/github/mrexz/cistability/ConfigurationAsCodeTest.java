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
        assertEquals("Create stand", views.get(2).getAlerts().getLongRunning().getStage());
        assertEquals(30, views.get(2).getAlerts().getLongRunning().getWarningMinutes());

        // the runtime views
        List<Section> sections = c.sections();
        assertEquals(
                List.of("components", "image-build", "image-validation"),
                sections.stream().map(Section::id).toList());
        Section.Match m = Section.match(sections, "components/ddb-build", "release/1.0", false);
        assertEquals("ddb", m.row());
        assertEquals("release", m.lane().key());
        assertEquals(1, sections.get(0).targets().size());

        List<Flow> flows = c.flows();
        assertEquals(1, flows.size());
        assertEquals(
                List.of("Merged & built", "Verified", "Published"),
                flows.get(0).steps().stream().map(Flow.Step::name).toList());
        assertEquals(java.util.Set.of("changelog"), flows.get(0).steps().get(2).linkBy());
        assertTrue(flows.get(0).leadTime().isEnabled());
        assertEquals(240, flows.get(0).leadTime().getCriticalMinutes());
        assertEquals("ci-notifications", flows.get(0).targets().get(0).getChannel());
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
        assertEquals(1, c.getFlows().size());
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
