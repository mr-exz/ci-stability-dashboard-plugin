package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Issue (task) keys in branch names, titles and commit messages, e.g. {@code OBJECT-123}. */
final class IssueKeys {

    static final int MAX_KEYS = 20;

    private IssueKeys() {}

    /**
     * The keys in a branch name (matched upper-cased too: {@code feature/object-123-fix}), then in the other
     * texts as they are, in order of appearance, without duplicates.
     */
    @NonNull
    static List<String> find(@NonNull Pattern key, @CheckForNull String branch, @NonNull List<String> texts) {
        Set<String> out = new LinkedHashSet<>();
        if (branch != null) {
            add(out, key, branch);
            add(out, key, branch.toUpperCase(Locale.ROOT));
        }
        for (String t : texts) {
            if (t != null) {
                add(out, key, t);
            }
        }
        return new ArrayList<>(out);
    }

    private static void add(Set<String> out, Pattern key, String text) {
        Matcher m = key.matcher(text);
        while (m.find() && out.size() < MAX_KEYS) {
            out.add(m.group());
        }
    }
}
