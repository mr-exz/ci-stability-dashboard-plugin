package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.console.ConsoleNote;
import hudson.model.InvisibleAction;
import hudson.model.Run;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a build produced (packages, images), as its {@code ciStabilityProduced} steps said. Kept with the build
 * (build.xml), so a recalculation finds it again; the store keeps it after the build is deleted.
 *
 * <p>{@link #of} is what is stored for a finished run: these, the archived artifacts that are packages or
 * images by their file name, and what its flow step's regex finds in its console log (a build that says nothing
 * itself).
 */
public final class ProducedAction extends InvisibleAction {

    private static final Logger LOGGER = Logger.getLogger(ProducedAction.class.getName());

    /** The most a run is stored with; the rest is dropped. */
    static final int MAX_ITEMS = 200;

    static final int MAX_NAME = 300;
    static final int MAX_KIND = 40;
    static final int MAX_URL = 2000;
    /** How many archived artifacts of a run are looked at. */
    static final int MAX_ARTIFACTS = 500;

    /** How much of a console log is read for a step's regex: the rest is not looked at. */
    static final long MAX_LOG_CHARS = 32L * 1024 * 1024;
    /** A longer line is cut before the regex sees it. */
    static final int MAX_LOG_LINE = 2000;

    private static final Pattern ANSI = Pattern.compile("\\u001B\\[[0-9;]*[A-Za-z]");

    /** Archived files that are packages or images: the end of the file name, and what it is listed as. */
    private static final Map<String, String> KINDS = Map.ofEntries(
            Map.entry(".rpm", "rpm"),
            Map.entry(".deb", "deb"),
            Map.entry(".apk", "apk"),
            Map.entry(".jar", "jar"),
            Map.entry(".war", "war"),
            Map.entry(".ear", "ear"),
            Map.entry(".hpi", "hpi"),
            Map.entry(".whl", "whl"),
            Map.entry(".nupkg", "nupkg"),
            Map.entry(".gem", "gem"),
            Map.entry(".img", "image"),
            Map.entry(".qcow2", "image"),
            Map.entry(".iso", "image"),
            Map.entry(".raw", "image"),
            Map.entry(".vmdk", "image"),
            Map.entry(".ova", "image"),
            Map.entry(".vhd", "image"),
            Map.entry(".vhdx", "image"));

    /** One produced thing; {@code stages}: the stages the step ran in, innermost first. */
    public static final class Item {
        private final String kind;
        private final String name;
        private final String url;
        private final ArrayList<String> stages;

        Item(@NonNull String kind, @NonNull String name, @CheckForNull String url, @NonNull List<String> stages) {
            this.kind = kind;
            this.name = name;
            this.url = url;
            this.stages = new ArrayList<>(stages);
        }

        @NonNull
        public String getKind() {
            return kind;
        }

        @NonNull
        public String getName() {
            return name;
        }

        @CheckForNull
        public String getUrl() {
            return url;
        }

        @NonNull
        public List<String> getStages() {
            return stages == null ? List.of() : List.copyOf(stages);
        }
    }

    private final ArrayList<Item> items = new ArrayList<>();

    @NonNull
    public synchronized List<Item> getItems() {
        return List.copyOf(items);
    }

    /**
     * Adds what is not there yet (the same kind and name: a step repeated by a retry), up to {@link #MAX_ITEMS}.
     * Returns how many were added.
     */
    synchronized int add(@NonNull List<Item> more) {
        int added = 0;
        for (Item m : more) {
            if (items.size() >= MAX_ITEMS) {
                break;
            }
            boolean known = false;
            for (Item i : items) {
                if (i.kind.equals(m.kind) && i.name.equals(m.name)) {
                    known = true;
                    break;
                }
            }
            if (!known) {
                items.add(m);
                added++;
            }
        }
        return added;
    }

    /** A text as it is stored: trimmed, one line, at most {@code max} characters; null when nothing is left. */
    @CheckForNull
    static String clean(@CheckForNull String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** A link the page may show: http or https only. */
    static boolean isWebUrl(@CheckForNull String url) {
        if (url == null) {
            return false;
        }
        String u = url.toLowerCase(Locale.ROOT);
        return u.startsWith("https://") || u.startsWith("http://");
    }

    /** What an archived file is by its name ({@code rpm}, {@code image}, ...), null: not a package or an image. */
    @CheckForNull
    static String kindOf(@NonNull String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> e : KINDS.entrySet()) {
            if (n.endsWith(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * The names a step's regex finds in the lines of a log, each once, in order: the group {@code name}, else the
     * first group, else the whole match.
     */
    @NonNull
    static List<String> namesIn(@NonNull BufferedReader log, @NonNull Pattern rule, int max) throws IOException {
        boolean named = rule.pattern().contains("(?<name>");
        Set<String> out = new java.util.LinkedHashSet<>();
        long read = 0;
        String line;
        while (out.size() < max && read < MAX_LOG_CHARS && (line = log.readLine()) != null) {
            read += line.length() + 1;
            String text = ANSI.matcher(ConsoleNote.removeNotes(line)).replaceAll("");
            if (text.length() > MAX_LOG_LINE) {
                text = text.substring(0, MAX_LOG_LINE);
            }
            Matcher m = rule.matcher(text);
            while (out.size() < max && m.find()) {
                String name = clean(named ? m.group("name") : m.groupCount() > 0 ? m.group(1) : m.group(), MAX_NAME);
                if (name != null) {
                    out.add(name);
                }
                if (m.end() == m.start()) {
                    break; // an empty match: no progress
                }
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * What a finished run produced: what its steps said, then its archived artifacts that are packages or images,
     * then what the regex of its flow steps ({@code logRules}) finds in its console log; a name once. Never
     * throws: a part that cannot be read gives nothing.
     */
    @NonNull
    static List<StatsStore.ProducedRow> of(
            @NonNull Run<?, ?> run, @NonNull String job, @NonNull List<Flow.Step> logRules) {
        List<StatsStore.ProducedRow> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int number = run.getNumber();
        try {
            ProducedAction a = run.getAction(ProducedAction.class);
            if (a != null) {
                for (Item i : a.getItems()) {
                    out.add(new StatsStore.ProducedRow(
                            job, number, out.size(), i.getKind(), i.getName(), i.getUrl(), i.getStages()));
                    names.add(i.getName());
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "CI stability: what " + run.getExternalizableId() + " produced", e);
        }
        try {
            for (Run<?, ?>.Artifact f : run.getArtifactsUpTo(MAX_ARTIFACTS)) {
                if (out.size() >= MAX_ITEMS) {
                    break;
                }
                String name = clean(f.getFileName(), MAX_NAME);
                String kind = name == null ? null : kindOf(name);
                if (kind != null && names.add(name)) {
                    out.add(new StatsStore.ProducedRow(
                            job, number, out.size(), kind, name, "artifact/" + f.getHref(), List.of()));
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "CI stability: the artifacts of " + run.getExternalizableId(), e);
        }
        for (Flow.Step rule : logRules) {
            Pattern p = rule.producedLog();
            if (p == null || out.size() >= MAX_ITEMS) {
                continue;
            }
            String kind = clean(rule.producedKind(), MAX_KIND);
            try (BufferedReader log =
                    new BufferedReader(new InputStreamReader(run.getLogInputStream(), run.getCharset()))) {
                for (String name : namesIn(log, p, MAX_ITEMS - out.size())) {
                    if (names.add(name)) {
                        out.add(new StatsStore.ProducedRow(
                                job, number, out.size(), kind == null ? "artifact" : kind, name, null, List.of()));
                    }
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.FINE, "CI stability: the log of " + run.getExternalizableId(), e);
            }
        }
        return out;
    }
}
