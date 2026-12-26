package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

class LogExcerptTest {

    @Test
    void theLinesAroundTheLastError() {
        List<String> log = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            log.add("step " + i);
        }
        log.add("dnf install libfoo-1.2.3");
        log.add("\u001B[31mERROR: No match for argument: libfoo-1.2.3\u001B[0m");
        log.add("[Pipeline] }");
        log.add("ERROR: script returned exit code 1");
        log.add("Finished: FAILURE");

        JSONObject out = LogExcerpt.pick(log);
        assertTrue(out.getBoolean("found"));
        JSONArray lines = out.getJSONArray("lines");
        assertEquals(LogExcerpt.BEFORE + 1 + 3, lines.size(), "12 lines before, the error, the 3 that end the log");
        JSONObject error = lines.getJSONObject(LogExcerpt.BEFORE);
        assertEquals("ERROR: No match for argument: libfoo-1.2.3", error.getString("text"), "without the colours");
        assertTrue(error.getBoolean("error"));
        assertFalse(lines.getJSONObject(lines.size() - 1).getBoolean("error"), "Finished: FAILURE is not the reason");
        assertFalse(lines.getJSONObject(lines.size() - 2).getBoolean("error"), "nor is the exit code of the step");
    }

    @Test
    void theEndOfTheLogWithoutAnErrorLine() {
        List<String> log = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            log.add("line " + i);
        }
        JSONObject out = LogExcerpt.pick(log);
        assertFalse(out.getBoolean("found"));
        JSONArray lines = out.getJSONArray("lines");
        assertEquals(LogExcerpt.BEFORE + LogExcerpt.AFTER, lines.size());
        assertEquals("line 39", lines.getJSONObject(lines.size() - 1).getString("text"));
        assertEquals(0, LogExcerpt.pick(List.of()).getJSONArray("lines").size());
    }
}
