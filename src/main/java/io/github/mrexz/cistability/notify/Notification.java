package io.github.mrexz.cistability.notify;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * One alert state change.
 *
 * @param kind WARNING, CRITICAL or RECOVERED
 * @param previous the level before the change (OK when it is new)
 * @param subject one line: what and where, e.g. "Components / ddb · Main — Red streak: 3 failed in a row"
 * @param detail more context, e.g. "last: master #412 FAILURE"
 * @param url the job page of the dashboard, when the Jenkins URL is configured
 */
public record Notification(
        @NonNull Kind kind,
        @NonNull String previous,
        @NonNull String subject,
        @NonNull String detail,
        @CheckForNull String url) {

    public enum Kind {
        WARNING,
        CRITICAL,
        RECOVERED
    }

    /** Markdown, as Mattermost (and most chat services) render it. */
    @NonNull
    public String markdown() {
        String icon =
                switch (kind) {
                    case CRITICAL -> ":red_circle:";
                    case WARNING -> ":warning:";
                    case RECOVERED -> ":white_check_mark:";
                };
        StringBuilder sb = new StringBuilder();
        sb.append(icon).append(" **").append(kind).append("**");
        if (kind == Kind.WARNING && "CRITICAL".equals(previous)) {
            sb.append(" (improved from CRITICAL)");
        }
        sb.append(" · ").append(subject);
        if (!detail.isEmpty()) {
            sb.append("\n").append(detail);
        }
        if (url != null) {
            sb.append("\n[Open in CI Stability](").append(url).append(")");
        }
        return sb.toString();
    }
}
