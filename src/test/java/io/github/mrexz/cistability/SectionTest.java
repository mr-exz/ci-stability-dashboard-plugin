package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The example views against realistic job and branch names. */
class SectionTest {

    private static final List<Section> S = Section.EXAMPLE;

    private static String lane(String project, String branch, boolean pr) {
        Section.Match m = Section.match(S, project, branch, pr);
        return m == null ? null : m.lane().key();
    }

    @Test
    void componentLanesByBranch() {
        Section.Match m = Section.match(S, "components/billing-build", "master", false);
        assertEquals("components", m.section().id());
        assertEquals("billing", m.row());
        assertEquals("main", m.lane().key());

        assertEquals("release", lane("components/billing-build", "release/1.2", false));
        assertEquals("release", lane("components/billing-build", "support/0.9", false));
        assertEquals("pr", lane("components/billing-model-build", "PR-12", true));
        assertEquals("dev", lane("components/billing-build", "dev/foo", false));
        assertEquals("dev", lane("components/billing-build", "feature/PROJ-1-x", false));
        assertEquals("dev", lane("components/billing-build", "bugfix/y", false));
        assertEquals("main", lane("components/web-build", "main", false));
    }

    @Test
    void untrackedJobs() {
        assertNull(Section.match(S, "components/billing-audit", "master", false), "not a build job");
        assertNull(Section.match(S, "components/nfs-kmod-build", "master", false), "not in the list");
        assertNull(Section.match(S, "billing-build", "master", false), "outside the components folder");
        assertNull(Section.match(S, "testbeds/create-vm", null, false));
    }

    @Test
    void imageAndPlainJob() {
        Section.Match img = Section.match(S, "image-build", "master", false);
        assertEquals("image", img.section().id());
        assertEquals("image-build", img.row(), "no (?<name>) group: the row is the job");
        assertEquals("pr", lane("image-build", "PR-52", true));

        Section.Match v = Section.match(S, "promote-component", null, false);
        assertEquals("image-validation", v.section().id());
        assertEquals(Section.ALL, v.lane(), "a plain job: one lane with every run");
    }

    @Test
    void firstMatchingRuleWins() {
        Section s = new Section(
                "x",
                "X",
                java.util.regex.Pattern.compile("p"),
                List.of(
                        Section.Lane.branches("Hotfix", "release/.*-hotfix"),
                        Section.Lane.branches("Release", "release/.*")));
        assertEquals("hotfix", s.lane("release/1-hotfix", false).key());
        assertEquals("release", s.lane("release/1", false).key());
        assertNull(s.lane("PR-1", true), "no PR rule: PRs of this view are not tracked");
        assertNull(s.lane("feature/z", false), "no catch-all rule");
    }
}
