package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/**
 * What the plugin did, for the dashboard's Log tab (administrators): recalculations, reads of pull requests,
 * alert evaluations and notifications, imports, configuration problems. Kept in memory, the newest
 * {@link #MAX} entries; empty again after a Jenkins restart. A repeat of a recent entry (same level, source and
 * message) counts up that entry instead of adding one.
 */
public final class ActivityLog {

    static final int MAX = 1000;

    /** How many of the newest entries a repeat is looked for in. */
    static final int REPEAT_WINDOW = 20;

    public enum Level {
        INFO,
        WARNING,
        ERROR
    }

    private static final class Entry {
        final Level level;
        final String source;
        final String message;
        final long firstMs;
        long atMs;
        int count = 1;

        Entry(Level level, String source, String message, long atMs) {
            this.level = level;
            this.source = source;
            this.message = message;
            this.firstMs = atMs;
            this.atMs = atMs;
        }

        boolean same(Level l, String s, String m) {
            return level == l && source.equals(s) && message.equals(m);
        }
    }

    private static final Deque<Entry> ENTRIES = new ArrayDeque<>();

    private ActivityLog() {}

    public static void info(@NonNull String source, @NonNull String message) {
        add(Level.INFO, source, message, System.currentTimeMillis());
    }

    public static void warning(@NonNull String source, @NonNull String message) {
        add(Level.WARNING, source, message, System.currentTimeMillis());
    }

    public static void error(@NonNull String source, @NonNull String message) {
        add(Level.ERROR, source, message, System.currentTimeMillis());
    }

    /** "message: cause" with the cause's message, or its class when it has none. */
    @NonNull
    static String withCause(@NonNull String message, @CheckForNull Throwable t) {
        if (t == null) {
            return message;
        }
        String m = t.getMessage();
        return message + ": " + (m == null || m.isBlank() ? t.getClass().getSimpleName() : m);
    }

    static synchronized void add(@NonNull Level level, @NonNull String source, @NonNull String message, long atMs) {
        int k = 0;
        for (Iterator<Entry> it = ENTRIES.descendingIterator(); it.hasNext() && k < REPEAT_WINDOW; k++) {
            Entry e = it.next();
            if (e.same(level, source, message)) {
                it.remove();
                e.atMs = atMs;
                e.count++;
                ENTRIES.addLast(e);
                return;
            }
        }
        ENTRIES.addLast(new Entry(level, source, message, atMs));
        while (ENTRIES.size() > MAX) {
            ENTRIES.removeFirst();
        }
    }

    /** Newest first. */
    @NonNull
    static synchronized JSONArray json() {
        JSONArray out = new JSONArray();
        for (Iterator<Entry> it = ENTRIES.descendingIterator(); it.hasNext(); ) {
            Entry e = it.next();
            JSONObject o = new JSONObject();
            o.put("at_ms", e.atMs);
            o.put("first_ms", e.firstMs);
            o.put("count", e.count);
            o.put("level", e.level.name());
            o.put("source", e.source);
            o.put("message", e.message);
            out.add(o);
        }
        return out;
    }

    /** Tests. */
    static synchronized void clear() {
        ENTRIES.clear();
    }
}
