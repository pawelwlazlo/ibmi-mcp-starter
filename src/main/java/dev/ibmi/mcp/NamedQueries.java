package dev.ibmi.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Named SQL tools defined in YAML. Each named query becomes its own MCP tool, so clients can call
 * curated business queries with typed parameters instead of writing SQL.
 *
 * <pre>
 * queries:
 *   - name: orders_by_status
 *     description: Orders filtered by status
 *     sql: SELECT ... WHERE STATUS = :status
 *     parameters:
 *       - name: status
 *         type: string
 *         description: OPEN, SHIPPED, INVOICED or CANCELLED
 * </pre>
 *
 * <p>Parameters use {@code :name} placeholders and are bound with a {@link java.sql.PreparedStatement};
 * values are never concatenated into SQL.
 */
public final class NamedQueries {

    public enum ParamType { STRING, INTEGER, DECIMAL, DATE }

    public record Param(String name, ParamType type, String description, boolean required) {}

    public record NamedQuery(String name, String description, String sql, List<Param> params, List<String> paramOrder) {}

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final Pattern PLACEHOLDER = Pattern.compile(":([a-zA-Z][a-zA-Z0-9_]*)");

    private final Map<String, NamedQuery> queries = new LinkedHashMap<>();

    private NamedQueries() {}

    public static NamedQueries load(ServerConfig config) {
        NamedQueries nq = new NamedQueries();
        if (config.namedQueriesFile() != null) {
            Path p = Path.of(config.namedQueriesFile());
            if (!Files.isRegularFile(p)) {
                throw new ServerConfig.ConfigException("Named queries file not found: " + p);
            }
            try (InputStream in = Files.newInputStream(p)) {
                nq.parse(in, p.toString());
            } catch (IOException e) {
                throw new ServerConfig.ConfigException("Cannot read named queries " + p + ": " + e.getMessage());
            }
        } else if (config.mode() == ServerConfig.Mode.DEMO) {
            try (InputStream in = NamedQueries.class.getResourceAsStream("/demo/named-queries.yaml")) {
                nq.parse(in, "classpath:/demo/named-queries.yaml");
            } catch (IOException e) {
                throw new ServerConfig.ConfigException("Cannot read bundled named queries: " + e.getMessage());
            }
        }
        return nq;
    }

    public List<NamedQuery> all() {
        return List.copyOf(queries.values());
    }

    public NamedQuery get(String name) {
        return queries.get(name);
    }

    @SuppressWarnings("unchecked")
    private void parse(InputStream in, String source) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        if (root == null) {
            return;
        }
        if (!(root instanceof Map<?, ?> m) || !(m.get("queries") instanceof List<?> list)) {
            throw new ServerConfig.ConfigException("Named queries file must contain a 'queries' list: " + source);
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> q)) {
                throw new ServerConfig.ConfigException("Each named query must be a mapping in " + source);
            }
            String name = String.valueOf(q.get("name"));
            if (!NAME.matcher(name).matches()) {
                throw new ServerConfig.ConfigException("Invalid named query name '" + name + "' in " + source);
            }
            if (queries.containsKey(name) || ToolNames.BUILT_IN.contains(name)) {
                throw new ServerConfig.ConfigException("Duplicate or reserved named query name '" + name + "' in " + source);
            }
            String sql = q.get("sql") == null ? "" : String.valueOf(q.get("sql"));
            String description = q.get("description") == null ? "Named query " + name : String.valueOf(q.get("description"));

            Map<String, Param> declared = new LinkedHashMap<>();
            if (q.get("parameters") instanceof List<?> ps) {
                for (Object po : ps) {
                    if (!(po instanceof Map<?, ?> pm)) {
                        throw new ServerConfig.ConfigException("Parameters of '" + name + "' must be mappings");
                    }
                    String pn = String.valueOf(pm.get("name"));
                    ParamType type;
                    try {
                        type = ParamType.valueOf(String.valueOf(pm.get("type") == null ? "string" : pm.get("type"))
                                .trim().toUpperCase(Locale.ROOT));
                    } catch (IllegalArgumentException e) {
                        throw new ServerConfig.ConfigException("Unknown parameter type for '" + pn + "' in '" + name + "'");
                    }
                    boolean required = pm.get("required") == null || Boolean.parseBoolean(String.valueOf(pm.get("required")));
                    declared.put(pn, new Param(pn, type, pm.get("description") == null ? "" : String.valueOf(pm.get("description")), required));
                }
            }

            // Validate SQL now, at startup, so a bad definition fails fast.
            SqlGuard.Analysis analysis;
            try {
                analysis = SqlGuard.validate(replacePlaceholdersForValidation(sql));
            } catch (SqlGuard.SqlRejectedException e) {
                throw new ServerConfig.ConfigException("Named query '" + name + "' rejected: " + e.getMessage());
            }

            List<String> order = new ArrayList<>();
            String jdbcSql = replacePlaceholders(sql.strip().replaceAll(";+$", "").strip(), order);
            for (String p : order) {
                if (!declared.containsKey(p)) {
                    throw new ServerConfig.ConfigException("Named query '" + name + "' uses undeclared parameter :" + p);
                }
            }
            queries.put(name, new NamedQuery(name, description, jdbcSql, List.copyOf(declared.values()), List.copyOf(order)));
        }
    }

    private static String replacePlaceholdersForValidation(String sql) {
        return replaceOutsideStrings(sql, new ArrayList<>());
    }

    static String replacePlaceholders(String sql, List<String> order) {
        return replaceOutsideStrings(sql, order);
    }

    /** Replaces :name with ? outside string literals and quoted identifiers. */
    private static String replaceOutsideStrings(String sql, List<String> order) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                char quote = c;
                out.append(c);
                i++;
                while (i < n) {
                    out.append(sql.charAt(i));
                    if (sql.charAt(i) == quote) {
                        if (i + 1 < n && sql.charAt(i + 1) == quote) {
                            out.append(quote);
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == ':' && i + 1 < n && Character.isLetter(sql.charAt(i + 1)) && (i == 0 || sql.charAt(i - 1) != ':')) {
                var m = PLACEHOLDER.matcher(sql).region(i, n);
                if (m.lookingAt()) {
                    order.add(m.group(1));
                    out.append('?');
                    i = m.end();
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }
}
