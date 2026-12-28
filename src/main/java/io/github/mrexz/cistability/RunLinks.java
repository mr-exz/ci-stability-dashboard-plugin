package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Cause;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.StringParameterValue;
import hudson.scm.ChangeLogSet;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jenkins.scm.RunWithSCM;

/**
 * Finds how a run relates to other runs, from what any Jenkins records — nothing product-specific:
 *
 * <ul>
 *   <li>{@code upstream}: the run was started by another run ({@code build job:}, "Build other projects",
 *       parameterized trigger: an {@link Cause.UpstreamCause});
 *   <li>{@code parameter}: a string parameter holds another run's URL (e.g. {@code SOURCE_URL});
 *   <li>{@code changelog}: a commit message of the run's changes mentions another run's URL (e.g. a bot that
 *       merges after a test run writes "Tested by: https://jenkins/job/x/12/").
 * </ul>
 *
 * <p>Delivery flows ({@link Flow}) follow these links from one step's run to the next.
 */
final class RunLinks {

    private static final Logger LOGGER = Logger.getLogger(RunLinks.class.getName());

    static final String UPSTREAM = "upstream";
    static final String PARAMETER = "parameter";
    static final String CHANGELOG = "changelog";

    /** A run URL: {@code .../job/a/job/b/42/} (absolute or relative); the job path and the number. */
    private static final Pattern RUN_URL =
            Pattern.compile("/job/((?:[^/\\s\"'<>()\\[\\]]+/job/)*[^/\\s\"'<>()\\[\\]]+)/(\\d+)(?=[/\\s\"'<>)\\]]|$)");

    private RunLinks() {}

    /** A run reference: job full name + build number. */
    record Ref(@NonNull String job, int number) {}

    /** Every run URL in a text, as job full name + number (job path segments URL-decoded once). */
    @NonNull
    static List<Ref> refs(@NonNull String text) {
        List<Ref> out = new ArrayList<>();
        Matcher m = RUN_URL.matcher(text);
        while (m.find()) {
            String[] segs = m.group(1).split("/job/");
            StringBuilder job = new StringBuilder();
            for (String seg : segs) {
                if (job.length() > 0) {
                    job.append('/');
                }
                job.append(percentDecode(seg));
            }
            try {
                out.add(new Ref(job.toString(), Integer.parseInt(m.group(2))));
            } catch (NumberFormatException e) {
                // a number too long for a build number: not a run URL
            }
        }
        return out;
    }

    /**
     * %XX decoding only ({@code +} stays a plus, unlike form decoding). A branch job "release%2F1.0" appears in
     * URLs as "release%252F1.0": decoded once it is the item name again.
     */
    @NonNull
    static String percentDecode(@NonNull String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < b.length; i++) {
            if (b[i] == '%' && i + 2 < b.length) {
                int hi = Character.digit(b[i + 1], 16);
                int lo = Character.digit(b[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo);
                    i += 2;
                    continue;
                }
            }
            out.write(b[i]);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** The links of a finished run. Never throws: a part that cannot be read gives no links. */
    @NonNull
    static List<StatsStore.LinkRow> of(@NonNull Run<?, ?> run, @NonNull String job) {
        Set<StatsStore.LinkRow> out = new LinkedHashSet<>();
        int number = run.getNumber();
        try {
            causes(out, job, number, run.getCauses());
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "causes of " + run.getExternalizableId(), e);
        }
        try {
            parameters(out, job, number, run.getAction(ParametersAction.class));
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "parameters of " + run.getExternalizableId(), e);
        }
        try {
            if (run instanceof RunWithSCM<?, ?> scm) {
                for (ChangeLogSet<? extends ChangeLogSet.Entry> set : scm.getChangeSets()) {
                    for (ChangeLogSet.Entry e : set) {
                        String msg = message(e);
                        for (Ref r : refs(msg)) {
                            add(out, job, number, r, CHANGELOG);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "changes of " + run.getExternalizableId(), e);
        }
        return new ArrayList<>(out);
    }

    /**
     * The whole commit message. {@link ChangeLogSet.Entry#getMsg()} is only the first line for git (its
     * {@code GitChangeSet.getComment()} is the whole message), and links usually sit in the body ("Verified: url").
     * Read by name, so no SCM plugin is needed.
     */
    @NonNull
    static String message(@NonNull ChangeLogSet.Entry e) {
        try {
            Method m = e.getClass().getMethod("getComment");
            if (m.getReturnType() == String.class) {
                Object v = m.invoke(e);
                if (v instanceof String full && !full.isBlank()) {
                    return full;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ex) {
            // no such method (another SCM): the summary below
        }
        String msg = e.getMsg();
        return msg == null ? "" : msg;
    }

    /**
     * The links of a build still in the Jenkins queue, as it will have them when it starts: what started it and
     * its parameters (it has no changes yet). Its number is not known: 0.
     */
    @NonNull
    static List<StatsStore.LinkRow> ofQueued(@NonNull Queue.Item item, @NonNull String job) {
        Set<StatsStore.LinkRow> out = new LinkedHashSet<>();
        try {
            causes(out, job, 0, item.getCauses());
            parameters(out, job, 0, item.getAction(ParametersAction.class));
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "links of queue item " + item.getId(), e);
        }
        return new ArrayList<>(out);
    }

    private static void causes(Set<StatsStore.LinkRow> out, String job, int number, List<Cause> causes) {
        for (Cause c : causes) {
            if (c instanceof Cause.UpstreamCause u) {
                add(out, job, number, new Ref(u.getUpstreamProject(), u.getUpstreamBuild()), UPSTREAM);
            }
        }
    }

    private static void parameters(Set<StatsStore.LinkRow> out, String job, int number, ParametersAction pa) {
        if (pa == null) {
            return;
        }
        for (ParameterValue v : pa.getAllParameters()) {
            if (v instanceof StringParameterValue s) {
                String value = s.getValue();
                if (value != null) {
                    for (Ref r : refs(value)) {
                        add(out, job, number, r, PARAMETER);
                    }
                }
            }
        }
    }

    private static void add(Set<StatsStore.LinkRow> out, String job, int number, Ref to, String kind) {
        if (to.job().equals(job) && to.number() == number) {
            return; // itself
        }
        out.add(new StatsStore.LinkRow(job, number, to.job(), to.number(), kind));
    }
}
