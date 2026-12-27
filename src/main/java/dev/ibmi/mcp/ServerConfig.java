package dev.ibmi.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Server configuration. Precedence: environment variables override the YAML file
 * ({@code IBMI_MCP_CONFIG}), which overrides safe defaults.
 *
 * <p>Secrets (the IBM i password) are read only from the environment and are never logged.
 */
public record ServerConfig(
        Mode mode,
        Set<String> allowedLibraries,
        Set<String> blockedLibraries,
        boolean allowUnqualified,
        int maxRows,
        int queryTimeoutSeconds,
        List<String> maskColumns,
        String auditFile,
        String namedQueriesFile,
        Ibmi ibmi) {

    public enum Mode { DEMO, IBMI }

    /** Connection settings for a real IBM i, used only when {@code mode == IBMI}. */
    public record Ibmi(String host, String user, String password, String defaultLibrary, Map<String, String> extraProperties) {
        @Override
        public String toString() {
            return "Ibmi[host=" + host + ", user=" + user + ", password=***, defaultLibrary=" + defaultLibrary + "]";
        }
    }

    public static final Set<String> DEFAULT_BLOCKED = Set.of(
            "QSYS", "QSYS2", "SYSIBM", "SYSIBMADM", "SYSPROC", "SYSTOOLS", "SYSFUN", "SYSCAT", "SYSSTAT",
            "INFORMATION_SCHEMA", "QGPL", "QTEMP", "QUSRSYS", "QRECOVERY", "QSPL", "QSYS2_SYSTEM");

    public static final List<String> DEFAULT_MASK_COLUMNS = List.of(
            "*PASSWORD*", "*PASSWD*", "*SECRET*", "*TOKEN*", "*PESEL*", "*SSN*", "*NATIONAL_ID*",
            "*CREDIT_CARD*", "*CARD_NUMBER*", "*IBAN*", "*SALARY*", "*EMAIL*", "*PHONE*");

    public static final class ConfigException extends RuntimeException {
        public ConfigException(String message) {
            super(message);
        }
    }

    public static ServerConfig load(Map<String, String> env) {
        Map<String, Object> yaml = Map.of();
        String configPath = trimToNull(env.get("IBMI_MCP_CONFIG"));
        if (configPath != null) {
            yaml = readYaml(Path.of(configPath));
        }
        return from(env, yaml, configPath == null ? null : Path.of(configPath).toAbsolutePath().getParent());
    }

    @SuppressWarnings("unchecked")
    static ServerConfig from(Map<String, String> env, Map<String, Object> yaml, Path baseDir) {
        Function<String, Object> y = key -> yaml.get(key);
        Map<String, Object> ibmiYaml = y.apply("ibmi") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();

        String modeText = firstNonNull(env.get("IBMI_MCP_MODE"), str(y.apply("mode")), "demo");
        Mode mode;
        try {
            mode = Mode.valueOf(modeText.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ConfigException("Unknown mode '" + modeText + "' (expected demo or ibmi)");
        }

        Set<String> allowed = new LinkedHashSet<>();
        List<String> allowedList = env.containsKey("IBMI_MCP_ALLOWED_LIBRARIES")
                ? splitList(env.get("IBMI_MCP_ALLOWED_LIBRARIES"))
                : list(y.apply("allowedLibraries"));
        if (allowedList.isEmpty() && mode == Mode.DEMO) {
            allowedList = List.of("DEMOAPP");
        }
        for (String s : allowedList) {
            allowed.add(s.trim().toUpperCase(Locale.ROOT));
        }
        if (mode == Mode.IBMI && allowed.isEmpty()) {
            throw new ConfigException("IBMI_MCP_ALLOWED_LIBRARIES (or allowedLibraries) must list at least one library in ibmi mode");
        }

        Set<String> blocked = new LinkedHashSet<>(DEFAULT_BLOCKED);
        List<String> extraBlocked = env.containsKey("IBMI_MCP_BLOCKED_LIBRARIES")
                ? splitList(env.get("IBMI_MCP_BLOCKED_LIBRARIES"))
                : list(y.apply("blockedLibraries"));
        for (String s : extraBlocked) {
            blocked.add(s.trim().toUpperCase(Locale.ROOT));
        }

        boolean allowUnqualified = bool(firstNonNull(env.get("IBMI_MCP_ALLOW_UNQUALIFIED"), str(y.apply("allowUnqualified")), "false"));
        int maxRows = integer(firstNonNull(env.get("IBMI_MCP_MAX_ROWS"), str(y.apply("maxRows")), "100"), "maxRows", 1, 10_000);
        int timeout = integer(firstNonNull(env.get("IBMI_MCP_QUERY_TIMEOUT_SECONDS"), str(y.apply("queryTimeoutSeconds")), "15"),
                "queryTimeoutSeconds", 1, 600);

        List<String> mask = env.containsKey("IBMI_MCP_MASK_COLUMNS")
                ? splitList(env.get("IBMI_MCP_MASK_COLUMNS"))
                : (y.apply("maskColumns") != null ? list(y.apply("maskColumns")) : DEFAULT_MASK_COLUMNS);
        List<String> maskUpper = new ArrayList<>();
        for (String m : mask) {
            if (!m.isBlank()) {
                maskUpper.add(m.trim().toUpperCase(Locale.ROOT));
            }
        }

        String auditFile = firstNonNull(trimToNull(env.get("IBMI_MCP_AUDIT_FILE")), resolve(str(y.apply("auditFile")), baseDir));
        String named = firstNonNull(trimToNull(env.get("IBMI_MCP_NAMED_QUERIES")), resolve(str(y.apply("namedQueries")), baseDir));

        Map<String, String> extra = new LinkedHashMap<>();
        if (ibmiYaml.get("properties") instanceof Map<?, ?> pm) {
            pm.forEach((k, v) -> extra.put(String.valueOf(k), String.valueOf(v)));
        }
        Ibmi ibmi = new Ibmi(
                trimToNull(env.get("IBMI_HOST")) != null ? env.get("IBMI_HOST").trim() : str(ibmiYaml.get("host")),
                trimToNull(env.get("IBMI_USER")),
                env.get("IBMI_PASSWORD"),
                firstNonNull(trimToNull(env.get("IBMI_DEFAULT_LIBRARY")), str(ibmiYaml.get("defaultLibrary"))),
                extra);

        if (mode == Mode.IBMI) {
            if (trimToNull(ibmi.host()) == null) {
                throw new ConfigException("IBMI_HOST (or ibmi.host) is required in ibmi mode");
            }
            if (trimToNull(ibmi.user()) == null || ibmi.password() == null || ibmi.password().isEmpty()) {
                throw new ConfigException("IBMI_USER and IBMI_PASSWORD environment variables are required in ibmi mode");
            }
        }
        return new ServerConfig(mode, Set.copyOf(allowed), Set.copyOf(blocked), allowUnqualified, maxRows, timeout,
                List.copyOf(maskUpper), auditFile, named, ibmi);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readYaml(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new ConfigException("Config file not found: " + path);
        }
        try (InputStream in = Files.newInputStream(path)) {
            Object o = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            if (o == null) {
                return Map.of();
            }
            if (!(o instanceof Map)) {
                throw new ConfigException("Config file must be a YAML mapping: " + path);
            }
            return (Map<String, Object>) o;
        } catch (IOException e) {
            throw new ConfigException("Cannot read config file " + path + ": " + e.getMessage());
        }
    }

    private static String resolve(String p, Path baseDir) {
        String t = trimToNull(p);
        if (t == null) {
            return null;
        }
        Path path = Path.of(t);
        if (!path.isAbsolute() && baseDir != null) {
            path = baseDir.resolve(path);
        }
        return path.toString();
    }

    static List<String> splitList(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) {
            return out;
        }
        for (String part : s.split(",")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    private static List<String> list(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) {
                if (x != null && !String.valueOf(x).isBlank()) {
                    out.add(String.valueOf(x).trim());
                }
            }
        } else if (o instanceof String s) {
            out.addAll(splitList(s));
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String firstNonNull(String... values) {
        for (String v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static boolean bool(String s) {
        return s != null && (s.trim().equalsIgnoreCase("true") || s.trim().equals("1") || s.trim().equalsIgnoreCase("yes"));
    }

    private static int integer(String s, String name, int min, int max) {
        try {
            int v = Integer.parseInt(s.trim());
            if (v < min || v > max) {
                throw new ConfigException(name + " must be between " + min + " and " + max);
            }
            return v;
        } catch (NumberFormatException e) {
            throw new ConfigException(name + " must be an integer");
        }
    }
}
