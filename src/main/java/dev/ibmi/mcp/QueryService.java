package dev.ibmi.mcp;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Read-only operations exposed as MCP tools, with allowlist checks, limits, masking and audit. */
public final class QueryService {

    public static final String MASK = "***";
    private static final Pattern IDENT = Pattern.compile("[A-Za-z0-9_#$@]{1,128}");

    /** A user-facing error: the message is safe to return to the MCP client. */
    public static final class ToolException extends RuntimeException {
        public ToolException(String message) {
            super(message);
        }
    }

    private final ServerConfig config;
    private final Database db;
    private final NamedQueries named;
    private final AuditLog audit;
    private final List<Pattern> maskPatterns;
    private final ThreadLocal<String> currentSql = new ThreadLocal<>();

    public QueryService(ServerConfig config, Database db, NamedQueries named, AuditLog audit) {
        this.config = config;
        this.db = db;
        this.named = named;
        this.audit = audit;
        this.maskPatterns = new ArrayList<>();
        for (String glob : config.maskColumns()) {
            maskPatterns.add(globToPattern(glob));
        }
    }

    public ServerConfig config() {
        return config;
    }

    public NamedQueries namedQueries() {
        return named;
    }

    // ---------------------------------------------------------------- metadata

    public Map<String, Object> serverInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", "ibmi-mcp-starter");
        m.put("version", version());
        m.put("mode", config.mode().name().toLowerCase(Locale.ROOT));
        m.put("readOnly", true);
        m.put("allowedLibraries", new TreeSet<>(config.allowedLibraries()));
        m.put("allowUnqualifiedTables", config.allowUnqualified());
        m.put("maxRows", config.maxRows());
        m.put("queryTimeoutSeconds", config.queryTimeoutSeconds());
        m.put("maskedColumnPatterns", config.maskColumns());
        m.put("namedQueries", named.all().stream().map(NamedQueries.NamedQuery::name).toList());
        if (config.mode() == ServerConfig.Mode.DEMO) {
            m.put("note", "Demo mode uses a synthetic in-memory database. Library HRDATA exists but is not allowlisted.");
        }
        return m;
    }

    static String version() {
        String v = QueryService.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    public Map<String, Object> listSchemas() {
        long start = System.nanoTime();
        Set<String> found = new TreeSet<>();
        try (Connection c = db.connect(); ResultSet rs = c.getMetaData().getSchemas()) {
            while (rs.next()) {
                String s = rs.getString("TABLE_SCHEM");
                if (s != null) {
                    found.add(s.trim().toUpperCase(Locale.ROOT));
                }
            }
        } catch (SQLException e) {
            audit.write(ToolNames.LIST_SCHEMAS, "error", null, null, false, ms(start), safeDbMessage(e));
            throw new ToolException("Database error: " + safeDbMessage(e));
        }
        List<String> visible = found.stream().filter(this::isAllowedLibrary).toList();
        audit.write(ToolNames.LIST_SCHEMAS, "ok", null, visible.size(), false, ms(start), null);
        return Map.of("schemas", visible);
    }

    public Map<String, Object> listTables(String schema) {
        long start = System.nanoTime();
        String lib = requireAllowedLibrary(schema, ToolNames.LIST_TABLES, start);
        List<Map<String, Object>> tables = new ArrayList<>();
        try (Connection c = db.connect();
             ResultSet rs = c.getMetaData().getTables(null, lib, "%", new String[] {"TABLE", "VIEW", "SYSTEM TABLE", "ALIAS", "MATERIALIZED VIEW"})) {
            while (rs.next()) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("name", rs.getString("TABLE_NAME"));
                t.put("type", rs.getString("TABLE_TYPE"));
                String remarks = rs.getString("REMARKS");
                if (remarks != null && !remarks.isBlank()) {
                    t.put("description", remarks);
                }
                tables.add(t);
            }
        } catch (SQLException e) {
            audit.write(ToolNames.LIST_TABLES, "error", null, null, false, ms(start), safeDbMessage(e));
            throw new ToolException("Database error: " + safeDbMessage(e));
        }
        audit.write(ToolNames.LIST_TABLES, "ok", null, tables.size(), false, ms(start), lib);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", lib);
        out.put("tables", tables);
        return out;
    }

    public Map<String, Object> describeTable(String schema, String table) {
        long start = System.nanoTime();
        String lib = requireAllowedLibrary(schema, ToolNames.DESCRIBE_TABLE, start);
        if (table == null || !IDENT.matcher(table.trim()).matches()) {
            throw new ToolException("Invalid table name");
        }
        String tbl = table.trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> columns = new ArrayList<>();
        try (Connection c = db.connect()) {
            DatabaseMetaData md = c.getMetaData();
            try (ResultSet rs = md.getColumns(null, lib, tbl, "%")) {
                while (rs.next()) {
                    String col = rs.getString("COLUMN_NAME");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", col);
                    m.put("type", rs.getString("TYPE_NAME"));
                    m.put("size", rs.getInt("COLUMN_SIZE"));
                    m.put("nullable", rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls);
                    if (isMasked(col)) {
                        m.put("masked", true);
                    }
                    String remarks = rs.getString("REMARKS");
                    if (remarks != null && !remarks.isBlank()) {
                        m.put("description", remarks);
                    }
                    columns.add(m);
                }
            }
        } catch (SQLException e) {
            audit.write(ToolNames.DESCRIBE_TABLE, "error", null, null, false, ms(start), safeDbMessage(e));
            throw new ToolException("Database error: " + safeDbMessage(e));
        }
        if (columns.isEmpty()) {
            audit.write(ToolNames.DESCRIBE_TABLE, "not_found", null, 0, false, ms(start), lib + "." + tbl);
            throw new ToolException("Table or view not found: " + lib + "." + tbl);
        }
        audit.write(ToolNames.DESCRIBE_TABLE, "ok", null, columns.size(), false, ms(start), lib + "." + tbl);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", lib);
        out.put("table", tbl);
        out.put("columns", columns);
        return out;
    }

    // ---------------------------------------------------------------- queries

    public Map<String, Object> runQuery(String sql, Integer maxRows) {
        long start = System.nanoTime();
        SqlGuard.Analysis analysis;
        try {
            analysis = SqlGuard.validate(sql);
            checkLibraries(analysis);
        } catch (SqlGuard.SqlRejectedException | ToolException e) {
            audit.write(ToolNames.RUN_QUERY, "rejected", sql, null, false, ms(start), e.getMessage());
            throw new ToolException(e.getMessage());
        }
        return execute(ToolNames.RUN_QUERY, analysis.sql(), List.of(), limit(maxRows), start, sql);
    }

    public Map<String, Object> runNamedQuery(String name, Map<String, Object> args, Integer maxRows) {
        long start = System.nanoTime();
        NamedQueries.NamedQuery q = name == null ? null : named.get(name);
        if (q == null) {
            audit.write(ToolNames.LIST_NAMED_QUERIES, "rejected", null, null, false, ms(start), "unknown named query " + name);
            throw new ToolException("Unknown named query: " + name);
        }
        try {
            checkLibraries(SqlGuard.validate(q.sql().replace("?", "NULL")));
        } catch (SqlGuard.SqlRejectedException | ToolException e) {
            audit.write(q.name(), "rejected", q.sql(), null, false, ms(start), e.getMessage());
            throw new ToolException(e.getMessage());
        }
        List<Object> values = new ArrayList<>();
        Map<String, Object> a = args == null ? Map.of() : args;
        for (String p : q.paramOrder()) {
            NamedQueries.Param def = q.params().stream().filter(x -> x.name().equals(p)).findFirst().orElseThrow();
            Object raw = a.get(p);
            if (raw == null) {
                if (def.required()) {
                    audit.write(q.name(), "rejected", q.sql(), null, false, ms(start), "missing parameter " + p);
                    throw new ToolException("Missing required parameter: " + p);
                }
                values.add(null);
                continue;
            }
            values.add(convert(def, raw));
        }
        return execute(q.name(), q.sql(), values, limit(maxRows), start, q.sql());
    }

    private Object convert(NamedQueries.Param def, Object raw) {
        String s = String.valueOf(raw).trim();
        try {
            return switch (def.type()) {
                case STRING -> String.valueOf(raw);
                case INTEGER -> raw instanceof Number n ? n.longValue() : Long.parseLong(s);
                case DECIMAL -> raw instanceof BigDecimal b ? b : new BigDecimal(s);
                case DATE -> Date.valueOf(LocalDate.parse(s));
            };
        } catch (NumberFormatException | DateTimeParseException e) {
            throw new ToolException("Parameter '" + def.name() + "' must be a " + def.type().name().toLowerCase(Locale.ROOT)
                    + (def.type() == NamedQueries.ParamType.DATE ? " (YYYY-MM-DD)" : ""));
        }
    }

    private Map<String, Object> execute(String tool, String sql, List<Object> params, int maxRows, long start, String auditSql) {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            if (!maskPatterns.isEmpty()) {
                String violation = ColumnLineage.inferenceViolation(c, db.mode(), sql, this::isMasked);
                if (violation != null) {
                    audit.write(tool, "rejected", auditSql, null, false, ms(start), "masked column inference: " + violation);
                    throw new ToolException("Query rejected: " + violation
                            + ". Masked columns may only be returned (as " + MASK + "), not used to filter, join,"
                            + " group, order or compare rows, because that can reveal their values.");
                }
            }
            ps.setQueryTimeout(config.queryTimeoutSeconds());
            ps.setMaxRows(maxRows + 1);
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                currentSql.set(sql);
                Map<String, Object> result = readResult(c, rs, maxRows, sql);
                int rows = ((List<?>) result.get("rows")).size();
                audit.write(tool, "ok", auditSql, rows, (Boolean) result.get("truncated"), ms(start), null);
                return result;
            }
        } catch (SQLTimeoutException e) {
            audit.write(tool, "timeout", auditSql, null, false, ms(start), null);
            throw new ToolException("Query timed out after " + config.queryTimeoutSeconds() + " s");
        } catch (SQLException e) {
            String msg = safeDbMessage(e);
            audit.write(tool, "error", auditSql, null, false, ms(start), msg);
            throw new ToolException("Database error: " + msg);
        }
    }

    private Map<String, Object> readResult(Connection c, ResultSet rs, int maxRows, String sql) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        List<String> columns = new ArrayList<>();
        List<String> baseNames = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            String label = md.getColumnLabel(i);
            if (label == null || label.isBlank()) {
                label = md.getColumnName(i);
            }
            columns.add(label);
            baseNames.add(md.getColumnName(i));
        }
        boolean[] masked = ColumnLineage.maskedColumns(c, db.mode(), sql, columns, baseNames, this::isMasked);
        // Defence in depth: identifiers of the outer select list that match a pattern still mask.
        List<String> selectItems = selectItems(sql);
        if (selectItems.size() == n) {
            for (int i = 0; i < n; i++) {
                masked[i] = masked[i] || referencesMaskedColumn(selectItems.get(i));
            }
        }
        List<String> maskedColumns = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (masked[i]) {
                maskedColumns.add(columns.get(i));
            }
        }
        List<List<Object>> rows = new ArrayList<>();
        boolean truncated = false;
        while (rs.next()) {
            if (rows.size() >= maxRows) {
                truncated = true;
                break;
            }
            List<Object> row = new ArrayList<>(n);
            for (int i = 1; i <= n; i++) {
                Object v = readValue(rs, i, md.getColumnType(i));
                if (masked[i - 1] && v != null) {
                    v = MASK;
                }
                row.add(v);
            }
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("rowCount", rows.size());
        out.put("truncated", truncated);
        if (truncated) {
            out.put("note", "Result limited to " + maxRows + " rows. Add filters or aggregation to narrow it.");
        }
        if (!maskedColumns.isEmpty()) {
            out.put("maskedColumns", maskedColumns);
        }
        return out;
    }

    private static Object readValue(ResultSet rs, int i, int type) throws SQLException {
        Object v = rs.getObject(i);
        if (v == null) {
            return null;
        }
        if (v instanceof BigDecimal b) {
            return b;
        }
        if (v instanceof Number || v instanceof Boolean) {
            return v;
        }
        if (v instanceof Date d) {
            return d.toString();
        }
        if (v instanceof Time t) {
            return t.toString();
        }
        if (v instanceof Timestamp t) {
            return t.toString();
        }
        if (v instanceof byte[] bytes) {
            return "<binary " + bytes.length + " bytes>";
        }
        if (v instanceof java.sql.Clob clob) {
            long len = Math.min(clob.length(), 10_000);
            return clob.getSubString(1, (int) len);
        }
        if (v instanceof java.sql.Blob blob) {
            return "<binary " + blob.length() + " bytes>";
        }
        String s = rs.getString(i);
        return s == null ? null : s.stripTrailing();
    }

    // ---------------------------------------------------------------- policy

    private int limit(Integer requested) {
        if (requested == null || requested <= 0) {
            return config.maxRows();
        }
        return Math.min(requested, config.maxRows());
    }

    boolean isAllowedLibrary(String lib) {
        String u = lib.toUpperCase(Locale.ROOT);
        return config.allowedLibraries().contains(u) && !config.blockedLibraries().contains(u);
    }

    private String requireAllowedLibrary(String schema, String tool, long start) {
        if (schema == null || schema.isBlank()) {
            throw new ToolException("Parameter 'schema' is required");
        }
        String lib = schema.trim().toUpperCase(Locale.ROOT);
        if (!IDENT.matcher(lib).matches() || !isAllowedLibrary(lib)) {
            audit.write(tool, "rejected", null, null, false, ms(start), "library not allowed: " + lib);
            throw new ToolException("Library not allowed: " + lib + ". Allowed: " + new TreeSet<>(config.allowedLibraries()));
        }
        return lib;
    }

    void checkLibraries(SqlGuard.Analysis analysis) {
        for (String schema : analysis.schemas()) {
            String u = schema.toUpperCase(Locale.ROOT);
            if (config.blockedLibraries().contains(u) || !config.allowedLibraries().contains(u)) {
                throw new ToolException("Library not allowed: " + schema + ". Allowed: " + new TreeSet<>(config.allowedLibraries()));
            }
        }
        if (analysis.schemas().isEmpty() && !config.allowUnqualified()) {
            throw new ToolException("Qualify every table with its library, e.g. DEMOAPP.CUSTOMERS. Allowed libraries: "
                    + new TreeSet<>(config.allowedLibraries()));
        }
    }

    boolean isMasked(String column) {
        if (column == null) {
            return false;
        }
        String u = column.trim().toUpperCase(Locale.ROOT);
        for (Pattern p : maskPatterns) {
            if (p.matcher(u).matches()) {
                return true;
            }
        }
        return false;
    }

    static Pattern globToPattern(String glob) {
        StringBuilder sb = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*') {
                sb.append(".*");
            } else if (c == '?') {
                sb.append('.');
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(sb.toString());
    }

    private static String safeDbMessage(SQLException e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        m = m.replaceAll("(?i)(password|pwd)\s*=\s*[^;\s]+", "$1=***");
        return m.length() > 500 ? m.substring(0, 500) + "..." : m;
    }

    private static long ms(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /**
     * Splits the select list of the outermost SELECT into items, so that a masked column that is
     * renamed ({@code EMAIL AS CONTACT}) or wrapped ({@code LOWER(EMAIL)}) is still masked.
     * Returns an empty list when the select list cannot be determined or contains {@code *}.
     */
    static List<String> selectItems(String sql) {
        if (sql == null) {
            return List.of();
        }
        String u = sql.toUpperCase(Locale.ROOT);
        int depth = 0;
        int start = -1;
        boolean inStr = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == (char) 39) {
                inStr = !inStr;
                continue;
            }
            if (inStr) {
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            } else if (depth == 0 && u.startsWith("SELECT", i) && (i == 0 || !Character.isLetterOrDigit(sql.charAt(i - 1)))) {
                start = i + 6;
                break;
            }
        }
        if (start < 0) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        depth = 0;
        inStr = false;
        for (int i = start; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == (char) 39) {
                inStr = !inStr;
            }
            if (!inStr) {
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                } else if (depth == 0 && u.startsWith("FROM", i) && Character.isWhitespace(sql.charAt(i - 1))
                        && (i + 4 >= sql.length() || !Character.isLetterOrDigit(sql.charAt(i + 4)))) {
                    break;
                } else if (depth == 0 && c == ',') {
                    items.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        items.add(cur.toString());
        for (String item : items) {
            if (item.contains("*")) {
                return List.of();
            }
        }
        return items;
    }

    private boolean referencesMaskedColumn(String item) {
        var m = Pattern.compile("[A-Za-z0-9_#$@]+").matcher(item);
        while (m.find()) {
            if (isMasked(m.group())) {
                return true;
            }
        }
        return false;
    }
}
