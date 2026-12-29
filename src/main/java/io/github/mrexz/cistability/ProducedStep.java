package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Extension;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jenkinsci.plugins.workflow.actions.LabelAction;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousStepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * {@code ciStabilityProduced kind: 'rpm', names: ['api-1.4.0-12.ab12cd3.x86_64.rpm'], url: 'https://repo/…'}: a
 * build says what it produced (packages, an image). The Lifecycle tab shows it with the build, under the stage
 * the step ran in, and finds the process by it.
 *
 * <p>It only notes the names with the build ({@link ProducedAction}): nothing is uploaded or read, and it never
 * fails the build.
 */
public class ProducedStep extends Step {

    private final String kind;
    private String name;
    private List<String> names;
    private String url;

    /** @param kind what it is: {@code rpm}, {@code image}, ... (free text) */
    @DataBoundConstructor
    public ProducedStep(String kind) {
        this.kind = kind;
    }

    public String getKind() {
        return kind;
    }

    public String getName() {
        return name;
    }

    /** One name. */
    @DataBoundSetter
    public void setName(String name) {
        this.name = name;
    }

    public List<String> getNames() {
        return names == null ? null : List.copyOf(names);
    }

    /** Several names of the same kind. */
    @DataBoundSetter
    public void setNames(List<String> names) {
        this.names = names == null ? null : new ArrayList<>(names);
    }

    public String getUrl() {
        return url;
    }

    /** Where it is (http or https): each name links there. */
    @DataBoundSetter
    public void setUrl(String url) {
        this.url = url;
    }

    @Override
    public StepExecution start(StepContext context) {
        return new Execution(context, this);
    }

    /** The stages a node is in ({@code stage}, a parallel branch), innermost first. */
    @NonNull
    static List<String> stagesOf(@CheckForNull FlowNode node) {
        List<String> out = new ArrayList<>();
        if (node == null) {
            return out;
        }
        for (BlockStartNode b : node.iterateEnclosingBlocks()) {
            LabelAction label = b.getPersistentAction(LabelAction.class);
            String n = label == null ? null : ProducedAction.clean(label.getDisplayName(), ProducedAction.MAX_NAME);
            if (n != null && !out.contains(n)) {
                out.add(n);
            }
        }
        return out;
    }

    /** The step's names as they are stored: {@code name} and {@code names}, cleaned, each once. */
    @NonNull
    List<String> cleanNames() {
        Set<String> out = new LinkedHashSet<>();
        List<String> all = new ArrayList<>();
        if (name != null) {
            all.add(name);
        }
        if (names != null) {
            all.addAll(names);
        }
        for (String n : all) {
            String c = ProducedAction.clean(n, ProducedAction.MAX_NAME);
            if (c != null) {
                out.add(c);
            }
        }
        return new ArrayList<>(out);
    }

    static final class Execution extends SynchronousStepExecution<Void> {

        private static final long serialVersionUID = 1L;

        @SuppressFBWarnings(value = "SE_TRANSIENT_FIELD_NOT_RESTORED", justification = "only used when it starts")
        private final transient ProducedStep step;

        Execution(@NonNull StepContext context, @NonNull ProducedStep step) {
            super(context);
            this.step = step;
        }

        @Override
        protected Void run() throws Exception {
            Run<?, ?> run = getContext().get(Run.class);
            TaskListener listener = getContext().get(TaskListener.class);
            if (run == null || listener == null) {
                return null;
            }
            try {
                note(run, listener, getContext().get(FlowNode.class));
            } catch (IOException | RuntimeException e) {
                // what a build produced is for the dashboard: not a reason to fail the build
                listener.getLogger().println("CI Stability: not recorded what the build produced: " + e);
            }
            return null;
        }

        private void note(Run<?, ?> run, TaskListener listener, @CheckForNull FlowNode node) throws IOException {
            String kind = ProducedAction.clean(step.kind, ProducedAction.MAX_KIND);
            List<String> names = step.cleanNames();
            if (kind == null || names.isEmpty()) {
                listener.getLogger().println("CI Stability: ciStabilityProduced needs a kind and a name: skipped");
                return;
            }
            String url = ProducedAction.clean(step.url, ProducedAction.MAX_URL);
            if (url != null && !ProducedAction.isWebUrl(url)) {
                listener.getLogger().println("CI Stability: url is not http(s), left out: " + url);
                url = null;
            }
            List<String> stages = stagesOf(node);
            List<ProducedAction.Item> items = new ArrayList<>();
            for (String n : names) {
                items.add(new ProducedAction.Item(kind, n, url, stages));
            }
            ProducedAction action;
            synchronized (run) { // parallel branches: one action per build
                action = run.getAction(ProducedAction.class);
                if (action == null) {
                    action = new ProducedAction();
                    run.addAction(action);
                }
            }
            int added = action.add(items);
            run.save();
            listener.getLogger()
                    .println("CI Stability: produced " + kind + " " + String.join(", ", names)
                            + (added < names.size()
                                    ? " (" + (names.size() - added) + " already noted or over the limit)"
                                    : ""));
        }
    }

    @Extension
    public static class DescriptorImpl extends StepDescriptor {

        @Override
        public String getFunctionName() {
            return "ciStabilityProduced";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "CI Stability: note what the build produced (packages, an image)";
        }

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Set.of(Run.class, TaskListener.class);
        }
    }
}
