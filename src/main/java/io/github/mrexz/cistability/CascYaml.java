package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.config.BitbucketSource;
import io.github.mrexz.cistability.config.FlowConfig;
import io.github.mrexz.cistability.config.JiraSource;
import io.github.mrexz.cistability.config.ViewConfig;
import io.github.mrexz.cistability.notify.Notifier;
import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorException;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.RootElementConfigurator;
import io.jenkins.plugins.casc.model.CNode;
import io.jenkins.plugins.casc.model.Mapping;
import io.jenkins.plugins.casc.model.Scalar;
import io.jenkins.plugins.casc.model.Sequence;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

/**
 * The configuration as JCasC YAML ({@code unclassified: ciStability:}), exported from and imported into the
 * dashboard — the same YAML a Configuration as Code file holds, so the three ways (the System form, this
 * import/export, JCasC at startup) are interchangeable.
 *
 * <p>Goes through JCasC's configurators for {@code unclassified} only, so nothing else in Jenkins is read or
 * changed, and JCasC's own configuration sources ("Reload existing configuration") stay as they are.
 *
 * <p>Only loaded when the configuration-as-code plugin is installed (an optional dependency): callers check
 * {@link CiStabilityAction#isCasc()} first, and this class is never referenced from code that runs without it.
 */
final class CascYaml {

    static final String SYMBOL = "ciStability";
    private static final String ROOT = "unclassified";

    private CascYaml() {}

    private static RootElementConfigurator<?> unclassified(ConfigurationContext ctx) throws ConfiguratorException {
        RootElementConfigurator<?> root = ctx.lookupRootElement(ROOT);
        if (root == null) {
            throw new ConfiguratorException("no '" + ROOT + "' root element");
        }
        return root;
    }

    /** The current configuration as a YAML document with only {@code unclassified: ciStability:}. */
    @NonNull
    static String export() throws Exception {
        ConfigurationContext ctx = new ConfigurationContext(ConfiguratorRegistry.get());
        CNode all = describe(unclassified(ctx), ctx);
        CNode mine = all instanceof Mapping m ? m.get(SYMBOL) : null;
        Map<String, Object> ours = new LinkedHashMap<>();
        ours.put(SYMBOL, mine == null ? new LinkedHashMap<>() : plain(mine));
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put(ROOT, ours);
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setWidth(120);
        return new Yaml(new Representer(o), o).dump(doc);
    }

    private static <T> CNode describe(RootElementConfigurator<T> root, ConfigurationContext ctx) throws Exception {
        return root.describe(root.getTargetComponent(ctx), ctx);
    }

    /** A JCasC node as plain maps, lists and scalars; keys "id", "name" first, then alphabetical. */
    private static Object plain(CNode n) throws ConfiguratorException {
        if (n instanceof Mapping m) {
            List<String> keys = new ArrayList<>(m.keySet());
            keys.sort((a, b) -> {
                int ra = rank(a);
                int rb = rank(b);
                return ra != rb ? Integer.compare(ra, rb) : a.compareTo(b);
            });
            Map<String, Object> out = new LinkedHashMap<>();
            for (String k : keys) {
                out.put(k, plain(m.get(k)));
            }
            return out;
        }
        if (n instanceof Sequence s) {
            List<Object> out = new ArrayList<>();
            for (CNode c : s) {
                out.add(plain(c));
            }
            return out;
        }
        Scalar s = n.asScalar();
        String v = s.getValue();
        return switch (s.getFormat()) {
            case BOOLEAN -> Boolean.valueOf(v);
            case NUMBER -> {
                try {
                    yield Long.valueOf(v);
                } catch (NumberFormatException e) {
                    yield v;
                }
            }
            case FLOATING -> {
                try {
                    yield Double.valueOf(v);
                } catch (NumberFormatException e) {
                    yield v;
                }
            }
            default -> v;
        };
    }

    private static int rank(String key) {
        return switch (key) {
            case "id" -> 0;
            case "name" -> 1;
            default -> 2;
        };
    }

    /** Plain YAML values as a JCasC node. */
    private static CNode node(Object v) {
        if (v instanceof Map<?, ?> m) {
            Mapping out = new Mapping();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), node(e.getValue()));
            }
            return out;
        }
        if (v instanceof List<?> l) {
            Sequence out = new Sequence();
            for (Object o : l) {
                out.add(node(o));
            }
            return out;
        }
        if (v instanceof Boolean b) {
            return new Scalar(b);
        }
        if (v instanceof Number num) {
            return new Scalar(num);
        }
        return new Scalar(v == null ? "" : v.toString());
    }

    /**
     * Apply a YAML document as this plugin's whole configuration: what it does not list is removed (as saving
     * the form), nothing outside {@code unclassified: ciStability:} is touched. Accepts the full form or a
     * document starting at {@code ciStability:}. On an error the previous configuration is restored.
     *
     * @throws IllegalArgumentException the document holds anything else, or is not YAML
     * @throws ConfiguratorException JCasC cannot apply it (unknown attribute, wrong type, ...)
     */
    static void apply(@NonNull String yaml) throws ConfiguratorException {
        Object block = block(yaml);
        Mapping doc = new Mapping();
        doc.put(SYMBOL, node(block == null ? Map.of() : block));

        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        List<Notifier> connections = new ArrayList<>(cfg.getConnections());
        List<ViewConfig> views = new ArrayList<>(cfg.getViews());
        List<FlowConfig> flows = new ArrayList<>(cfg.getFlows());
        BitbucketSource bitbucket = cfg.getBitbucket();
        JiraSource jira = cfg.getJira();
        try {
            cfg.setConnections(List.of());
            cfg.setViews(List.of());
            cfg.setFlows(List.of());
            cfg.setBitbucket(null);
            cfg.setJira(null);
            ConfigurationContext ctx = new ConfigurationContext(ConfiguratorRegistry.get());
            unclassified(ctx).configure(doc, ctx);
        } catch (RuntimeException e) { // ConfiguratorException is one
            cfg.setConnections(connections);
            cfg.setViews(views);
            cfg.setFlows(flows);
            cfg.setBitbucket(bitbucket);
            cfg.setJira(jira);
            throw e;
        }
    }

    /** The value of {@code ciStability}, checked to be the only thing in the document. */
    static Object block(@NonNull String yaml) {
        Object parsed;
        try {
            parsed = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Not valid YAML: " + e.getMessage(), e);
        }
        if (!(parsed instanceof Map<?, ?> top) || top.isEmpty()) {
            throw new IllegalArgumentException("Expected a mapping with 'unclassified: ciStability:'.");
        }
        if (top.size() == 1 && top.containsKey(SYMBOL)) {
            return checkMap(top.get(SYMBOL));
        }
        if (top.size() == 1 && top.get(ROOT) instanceof Map<?, ?> u && u.size() == 1 && u.containsKey(SYMBOL)) {
            return checkMap(u.get(SYMBOL));
        }
        throw new IllegalArgumentException("Only 'unclassified: ciStability:' can be imported here; found "
                + top.keySet()
                + (top.get(ROOT) instanceof Map<?, ?> u2 ? " with unclassified: " + u2.keySet() : "")
                + ". Apply other settings through Manage Jenkins → Configuration as Code.");
    }

    private static Object checkMap(Object v) {
        if (v != null && !(v instanceof Map)) {
            throw new IllegalArgumentException("'ciStability:' must be a mapping (connections, views, flows).");
        }
        return v;
    }
}
