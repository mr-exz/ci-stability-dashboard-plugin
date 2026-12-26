package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import java.util.regex.Pattern;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/**
 * The part of a build's console log that says why it failed (the History tab's process details): the lines
 * around the last line that looks like an error, else the end of the log.
 */
final class LogExcerpt {

    /** How much of the end of the log is searched. */
    static final int TAIL = 600;

    static final int BEFORE = 12;
    static final int AFTER = 5;
    static final int MAX_LINE = 400;

    /** A line that names a failure. Jenkins' own closing lines ("Finished: FAILURE") are not what failed. */
    private static final Pattern ERROR = Pattern.compile(
            "(?i)(\\berror\\b|\\bexception\\b|\\bfatal\\b|\\bfailed\\b|\\bfailure\\b|traceback|no match for|"
                    + "not found|permission denied|exit code [1-9]|exited with [1-9])");

    private static final Pattern CLOSING = Pattern.compile("^(Finished: |\\[Pipeline\\] |ERROR: script returned exit)");

    /** ANSI colour sequences, when the log was not rendered through AnsiColor. */
    private static final Pattern ANSI = Pattern.compile("\\u001B\\[[0-9;]*[A-Za-z]");

    private LogExcerpt() {}

    static boolean isError(@NonNull String line) {
        return ERROR.matcher(line).find() && !CLOSING.matcher(line).find();
    }

    /**
     * @param tail the last lines of the log, oldest first
     * @return {@code lines}: each with {@code text} and {@code error}; {@code found}: whether an error line was
     *     found (else the lines are just the end of the log)
     */
    @NonNull
    static JSONObject pick(@NonNull List<String> tail) {
        int at = -1;
        for (int i = tail.size() - 1; i >= 0; i--) {
            if (isError(clean(tail.get(i)))) {
                at = i;
                break;
            }
        }
        // the first line of that block of errors: a stack trace or a list of errors starts above its last line
        int first = at;
        while (first > 0 && at - first < BEFORE && isError(clean(tail.get(first - 1)))) {
            first--;
        }
        int from = at < 0 ? Math.max(0, tail.size() - BEFORE - AFTER) : Math.max(0, first - BEFORE);
        int to = at < 0 ? tail.size() : Math.min(tail.size(), at + AFTER + 1);
        JSONArray lines = new JSONArray();
        for (int i = from; i < to; i++) {
            String text = clean(tail.get(i));
            JSONObject o = new JSONObject();
            o.put("text", text.length() > MAX_LINE ? text.substring(0, MAX_LINE) + "…" : text);
            o.put("error", at >= 0 && i >= first && i <= at && isError(text));
            lines.add(o);
        }
        JSONObject out = new JSONObject();
        out.put("found", at >= 0);
        out.put("lines", lines);
        return out;
    }

    private static String clean(String line) {
        return ANSI.matcher(line).replaceAll("").stripTrailing();
    }
}
