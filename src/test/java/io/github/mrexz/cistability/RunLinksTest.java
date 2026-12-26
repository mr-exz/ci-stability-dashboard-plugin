package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class RunLinksTest {

    @Test
    void runUrlsInText() {
        List<RunLinks.Ref> refs = RunLinks.refs("Update billing\n\nReleased by: components/billing-build/master #412\n"
                + "Verified: https://jenkins.example.com/job/promote-component/88/\n"
                + "see also /jenkins/job/components/job/billing-build/job/master/412/console");
        assertEquals(
                List.of(
                        new RunLinks.Ref("promote-component", 88),
                        new RunLinks.Ref("components/billing-build/master", 412)),
                refs);
    }

    @Test
    void encodedBranchJobsAndNonRunUrls() {
        assertEquals(
                List.of(new RunLinks.Ref("components/billing-build/release%2F1.0", 7)),
                RunLinks.refs("https://j/job/components/job/billing-build/job/release%252F1.0/7/"),
                "decoded once: the branch item name");
        assertTrue(RunLinks.refs("https://j/job/x/lastSuccessfulBuild/ and https://j/job/x/")
                .isEmpty());
        assertEquals(List.of(new RunLinks.Ref("x", 3)), RunLinks.refs("(https://j/job/x/3)"), "closing bracket");
        assertEquals("a+b c", RunLinks.percentDecode("a+b%20c"), "a plus stays a plus");
    }

    /** As git's GitChangeSet: getMsg() is the summary line, getComment() the whole message. */
    public static final class GitLikeEntry extends hudson.scm.ChangeLogSet.Entry {
        private final String comment;

        GitLikeEntry(String comment) {
            this.comment = comment;
        }

        @Override
        public String getMsg() {
            return comment.lines().findFirst().orElse("");
        }

        public String getComment() {
            return comment;
        }

        @Override
        public hudson.model.User getAuthor() {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.Collection<String> getAffectedPaths() {
            return List.of();
        }
    }

    @Test
    void theWholeCommitMessageIsRead() {
        String msg = "Update s3gw (components/search-build/master #175)\n\n- s3gw 1.2\n\n"
                + "Verified: https://jenkins.example.com/job/promote-component/2/\n";
        assertEquals(msg, RunLinks.message(new GitLikeEntry(msg)));
        assertEquals(
                List.of(new RunLinks.Ref("promote-component", 2)),
                RunLinks.refs(RunLinks.message(new GitLikeEntry(msg))));
    }
}
