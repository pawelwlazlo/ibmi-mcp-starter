package dev.ibmi.mcp;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Lineage-based column masking.
 *
 * <p>Parses a read-only statement (already accepted by {@link SqlGuard}) into query expressions and
 * computes, for every output column, the set of base column names it derives from. Subqueries,
 * derived tables (including derived column lists), common table expressions (including CTE column
 * lists), set operations and views are followed to their sources, so renaming a sensitive column
 * inside a subquery or CTE does not hide it.
 *
 * <p>The analysis is deliberately fail-safe: anything it cannot follow (unknown syntax, unreadable
 * view definitions, unresolved references in the presence of unknown sources, output shapes that do
 * not match the JDBC result) marks the affected output columns as {@code unknown}, and unknown
 * columns are masked.
 */
final class ColumnLineage {

    /** Lineage of one output column. {@code sources} holds upper-case base column names. */
    record Lin(Set<String> sources, boolean unknown) {
        static final Lin EMPTY = new Lin(Set.of(), false);
        static final Lin UNKNOWN = new Lin(Set.of(), true);

        static Lin of(String column) {
            return new Lin(Set.of(column.toUpperCase(Locale.ROOT)), false);
        }

        Lin plus(Lin o) {
            if (o == null) {
                return this;
            }
            Set<String> s = new LinkedHashSet<>(sources);
            s.addAll(o.sources);
            return new Lin(s, unknown || o.unknown);
        }
    }

    /** One output column of a query expression or table source. */
    record Col(String name, Lin lin) {}

    /** Output columns of a query expression; {@code cols == null} means the shape is unknown. */
    record Rel(List<Col> cols) {
        static final Rel UNKNOWN = new Rel(null);

        boolean known() {
            return cols != null;
        }
    }

    /** A FROM source with its alias (or table name) used as qualifier. */
    private record Source(String qualifier, Rel rel) {}

    private static final class Scope {
        final List<Source> sources = new ArrayList<>();
        final Scope parent;
        /** Output columns of the enclosing query, used to resolve aliases of derived tables lazily. */
        List<Col> outputs;

        Scope(Scope parent) {
            this.parent = parent;
        }
    }

    private enum K { WORD, QID, STR, NUM, SYM }

    private record T(K k, String v) {
        boolean w(String s) {
            return k == K.WORD && v.equalsIgnoreCase(s);
        }

        boolean sym(String s) {
            return k == K.SYM && v.equals(s);
        }

        boolean id() {
            return k == K.WORD || k == K.QID;
        }

        /** Normalized identifier: unquoted names are upper case, quoted names keep their case. */
        String name() {
            return k == K.WORD ? v.toUpperCase(Locale.ROOT) : v;
        }
    }

    private static final Set<String> CLAUSE_WORDS = Set.of(
            "WHERE", "GROUP", "HAVING", "ORDER", "UNION", "EXCEPT", "INTERSECT", "FETCH", "LIMIT", "OFFSET",
            "FOR", "WINDOW", "QUALIFY", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "OUTER", "ON",
            "USING", "WITH", "SELECT", "FROM", "SET", "START");

    private static final Set<String> EXPR_KEYWORDS = Set.of(
            "AS", "AND", "OR", "NOT", "IS", "NULL", "LIKE", "IN", "BETWEEN", "CASE", "WHEN", "THEN", "ELSE",
            "END", "EXISTS", "DISTINCT", "ALL", "ANY", "SOME", "ESCAPE", "CAST", "OVER", "PARTITION", "BY",
            "ORDER", "ASC", "DESC", "ROWS", "RANGE", "GROUPS", "UNBOUNDED", "PRECEDING", "FOLLOWING",
            "CURRENT", "ROW", "TRUE", "FALSE", "UNKNOWN", "INTERVAL", "SEPARATOR", "WITHIN", "FILTER",
            "IGNORE", "RESPECT", "NULLS", "FIRST", "LAST", "COLLATE", "SELECT", "FROM", "WHERE", "GROUP",
            "HAVING", "UNION", "EXCEPT", "INTERSECT", "DAY", "DAYS", "MONTH", "MONTHS", "YEAR", "YEARS",
            "HOUR", "HOURS", "MINUTE", "MINUTES", "SECOND", "SECONDS", "MICROSECOND", "MICROSECONDS",
            "BOTH", "LEADING", "TRAILING", "USING", "FORMAT", "ON", "OVERFLOW", "ERROR", "TRUNCATE",
            "WITHOUT", "COUNT", "VALUE", "AT", "LOCAL", "TIME", "ZONE", "DEFAULT", "NEXT", "ONLY");

    private static final Set<String> TYPE_WORDS = Set.of(
            "CHAR", "CHARACTER", "VARCHAR", "CLOB", "GRAPHIC", "VARGRAPHIC", "DBCLOB", "BINARY", "VARBINARY",
            "BLOB", "SMALLINT", "INTEGER", "INT", "BIGINT", "DECIMAL", "DEC", "NUMERIC", "NUM", "REAL",
            "FLOAT", "DOUBLE", "DECFLOAT", "DATE", "TIME", "TIMESTAMP", "BOOLEAN", "XML", "ROWID",
            "DATALINK", "NCHAR", "NVARCHAR", "NCLOB", "PRECISION", "VARYING", "LARGE", "OBJECT");

    private final Catalog catalog;
    /** Predicate deciding whether a base column name is masked; null disables the inference check. */
    private final Predicate<String> maskedName;
    /** Set when a masked (or unknown-origin) column influences rows, order or duplicates without being output. */
    private String inference;

    private ColumnLineage(Catalog catalog) {
        this(catalog, null);
    }

    private ColumnLineage(Catalog catalog, Predicate<String> maskedName) {
        this.catalog = catalog;
        this.maskedName = maskedName;
    }

    /**
     * Checks whether a statement can reveal values of masked columns through constructs that do not
     * return them: {@code WHERE}, {@code HAVING}, {@code QUALIFY}, {@code JOIN} conditions,
     * {@code GROUP BY}, {@code ORDER BY}, window specifications, duplicate elimination and the same
     * constructs inside subqueries, CTEs and views.
     *
     * @return a short reason when the statement must be rejected, otherwise {@code null}. Fails safe:
     *     a statement that cannot be analyzed is rejected.
     */
    static String inferenceViolation(Connection c, ServerConfig.Mode mode, String sql, Predicate<String> maskedName) {
        ColumnLineage a = new ColumnLineage(new Catalog(c, mode), maskedName);
        try {
            a.statement(sql);
        } catch (RuntimeException e) {
            return "the statement could not be analyzed for masked columns";
        }
        return a.inference;
    }

    private void flag(String reason) {
        if (maskedName != null && inference == null) {
            inference = reason;
        }
    }

    private boolean sensitive(Lin lin) {
        return maskedName != null && isSensitive(lin, maskedName);
    }

    /**
     * Returns, for each result column (in JDBC order, with the given labels), whether it must be
     * masked. Fails safe: if the statement cannot be analyzed or its output shape does not match the
     * result, every column is masked.
     */
    static boolean[] maskedColumns(Connection c, ServerConfig.Mode mode, String sql, List<String> labels,
            List<String> baseNames, Predicate<String> maskedName) {
        int n = labels.size();
        boolean[] out = new boolean[n];
        Rel rel;
        try {
            ColumnLineage a = new ColumnLineage(new Catalog(c, mode));
            rel = a.statement(sql);
        } catch (RuntimeException e) {
            rel = Rel.UNKNOWN;
        }
        if (!rel.known() || rel.cols().size() != n) {
            // Shape mismatch: try to align by label before giving up and masking everything.
            if (rel.known()) {
                for (int i = 0; i < n; i++) {
                    out[i] = true;
                    for (Col col : rel.cols()) {
                        if (col.name() != null && col.name().equalsIgnoreCase(labels.get(i))) {
                            out[i] = maskedName.test(labels.get(i)) || isSensitive(col.lin(), maskedName);
                            break;
                        }
                    }
                }
                return out;
            }
            java.util.Arrays.fill(out, true);
            return out;
        }
        for (int i = 0; i < n; i++) {
            String label = labels.get(i);
            String base = baseNames.get(i);
            out[i] = (label != null && maskedName.test(label)) || (base != null && maskedName.test(base))
                    || isSensitive(rel.cols().get(i).lin(), maskedName);
        }
        return out;
    }

    private static boolean isSensitive(Lin lin, Predicate<String> maskedName) {
        if (lin.unknown()) {
            return true;
        }
        for (String s : lin.sources()) {
            if (maskedName.test(s)) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- catalog

    /** Looks up table kinds, columns and view definitions through JDBC metadata and the catalog. */
    private static final class Catalog {
        private final Connection c;
        private final ServerConfig.Mode mode;
        private final Map<String, String> kinds = new HashMap<>();
        private final Map<String, List<String>> columns = new HashMap<>();
        private final Map<String, Rel> views = new HashMap<>();
        private final Set<String> resolving = new HashSet<>();
        ColumnLineage owner;

        Catalog(Connection c, ServerConfig.Mode mode) {
            this.c = c;
            this.mode = mode;
        }

        /** TABLE, VIEW or OTHER; null when the object was not found. */
        String kind(String schema, String table) {
            String key = schema + "." + table;
            if (kinds.containsKey(key)) {
                return kinds.get(key);
            }
            String kind = null;
            try {
                DatabaseMetaData md = c.getMetaData();
                try (ResultSet rs = md.getTables(null, schema, table, null)) {
                    while (rs.next()) {
                        if (!table.equalsIgnoreCase(rs.getString("TABLE_NAME"))) {
                            continue;
                        }
                        String t = String.valueOf(rs.getString("TABLE_TYPE")).toUpperCase(Locale.ROOT);
                        if (t.contains("VIEW")) {
                            kind = "VIEW";
                        } else if (t.equals("TABLE") || t.equals("BASE TABLE")) {
                            kind = "TABLE";
                        } else {
                            kind = "OTHER";
                        }
                    }
                }
            } catch (SQLException e) {
                kind = "OTHER";
            }
            kinds.put(key, kind);
            return kind;
        }

        List<String> columns(String schema, String table) {
            String key = schema + "." + table;
            if (columns.containsKey(key)) {
                return columns.get(key);
            }
            List<String> cols = new ArrayList<>();
            try {
                try (ResultSet rs = c.getMetaData().getColumns(null, schema, table, "%")) {
                    java.util.TreeMap<Integer, String> ordered = new java.util.TreeMap<>();
                    while (rs.next()) {
                        ordered.put(rs.getInt("ORDINAL_POSITION"), rs.getString("COLUMN_NAME"));
                    }
                    cols.addAll(ordered.values());
                }
            } catch (SQLException e) {
                cols.clear();
            }
            List<String> res = cols.isEmpty() ? null : cols;
            columns.put(key, res);
            return res;
        }

        String viewDefinition(String schema, String view) {
            String sql = mode == ServerConfig.Mode.DEMO
                    ? "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
                    : "SELECT VIEW_DEFINITION FROM QSYS2.SYSVIEWS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, schema);
                ps.setString(2, view);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String def = rs.getString(1);
                        return def == null || def.isBlank() ? null : def;
                    }
                }
            } catch (SQLException e) {
                return null;
            }
            return null;
        }
    }

    private Rel statement(String sql) {
        List<T> t = tokenize(sql);
        if (!t.isEmpty() && t.get(t.size() - 1).sym(";")) {
            t = t.subList(0, t.size() - 1);
        }
        catalog.owner = this;
        P p = new P(t);
        Rel r = p.queryExpression(new HashMap<>(), 0);
        return r;
    }

    // ---------------------------------------------------------------- tokenizer

    private static List<T> tokenize(String sql) {
        List<T> out = new ArrayList<>();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (ch == '\'') {
                int j = i + 1;
                while (j < n) {
                    if (sql.charAt(j) == '\'') {
                        if (j + 1 < n && sql.charAt(j + 1) == '\'') {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                if (j >= n) {
                    throw new IllegalArgumentException("unterminated string");
                }
                out.add(new T(K.STR, sql.substring(i + 1, j)));
                i = j + 1;
                continue;
            }
            if (ch == '"') {
                int j = i + 1;
                StringBuilder sb = new StringBuilder();
                while (j < n) {
                    if (sql.charAt(j) == '"') {
                        if (j + 1 < n && sql.charAt(j + 1) == '"') {
                            sb.append('"');
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    sb.append(sql.charAt(j));
                    j++;
                }
                if (j >= n) {
                    throw new IllegalArgumentException("unterminated identifier");
                }
                out.add(new T(K.QID, sb.toString()));
                i = j + 1;
                continue;
            }
            if (Character.isLetter(ch) || ch == '_' || ch == '#' || ch == '$' || ch == '@') {
                int j = i + 1;
                while (j < n) {
                    char d = sql.charAt(j);
                    if (Character.isLetterOrDigit(d) || d == '_' || d == '#' || d == '$' || d == '@') {
                        j++;
                    } else {
                        break;
                    }
                }
                out.add(new T(K.WORD, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (Character.isDigit(ch)) {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '.')) {
                    j++;
                }
                out.add(new T(K.NUM, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (i + 1 < n) {
                String two = sql.substring(i, i + 2);
                if (two.equals("||") || two.equals("<>") || two.equals("<=") || two.equals(">=")
                        || two.equals("!=") || two.equals("=>") || two.equals("**")) {
                    out.add(new T(K.SYM, two));
                    i += 2;
                    continue;
                }
            }
            out.add(new T(K.SYM, String.valueOf(ch)));
            i++;
        }
        return out;
    }

    // ---------------------------------------------------------------- parser

    private static final class ParseFail extends RuntimeException {
        ParseFail(String m) {
            super(m);
        }
    }

    /** CTE bindings visible in a scope: name -> output relation. */
    private final class P {
        final List<T> t;
        int i;
        /** Scope of the enclosing query for correlated subqueries, or null. */
        final Scope outer;
        /** Output columns that ORDER BY after a set operation refers to. */
        List<Col> orderContext;
        /** ORDER BY keys of a set-operation operand, re-checked against the combined result. */
        final List<Object[]> deferredOrder = new ArrayList<>();
        final Set<String> namedWindowRefs = new HashSet<>();

        P(List<T> t) {
            this(t, null);
        }

        P(List<T> t, Scope outer) {
            this.t = t;
            this.outer = outer;
        }

        boolean end() {
            return i >= t.size();
        }

        T peek() {
            return end() ? new T(K.SYM, "<end>") : t.get(i);
        }

        T peek(int k) {
            return i + k >= t.size() ? new T(K.SYM, "<end>") : t.get(i + k);
        }

        T next() {
            T x = peek();
            i++;
            return x;
        }

        boolean acceptWord(String w) {
            if (peek().w(w)) {
                i++;
                return true;
            }
            return false;
        }

        boolean acceptSym(String s) {
            if (peek().sym(s)) {
                i++;
                return true;
            }
            return false;
        }

        void expectSym(String s) {
            if (!acceptSym(s)) {
                throw new ParseFail("expected " + s);
            }
        }

        int matchingParen(int open) {
            int depth = 0;
            for (int k = open; k < t.size(); k++) {
                if (t.get(k).sym("(")) {
                    depth++;
                } else if (t.get(k).sym(")")) {
                    depth--;
                    if (depth == 0) {
                        return k;
                    }
                }
            }
            throw new ParseFail("unbalanced");
        }

        /** [WITH ...] query [ORDER BY ...] */
        Rel queryExpression(Map<String, Rel> ctes, int depth) {
            if (depth > 20) {
                return Rel.UNKNOWN;
            }
            Map<String, Rel> env = ctes;
            if (peek().w("WITH")) {
                env = new HashMap<>(ctes);
                i++;
                acceptWord("RECURSIVE");
                while (true) {
                    if (!peek().id()) {
                        throw new ParseFail("CTE name expected");
                    }
                    String name = next().name().toUpperCase(Locale.ROOT);
                    List<String> colNames = null;
                    if (peek().sym("(")) {
                        colNames = columnNameList();
                    }
                    if (!acceptWord("AS")) {
                        throw new ParseFail("AS expected");
                    }
                    expectSym("(");
                    // Make the CTE visible to itself as unknown (recursive references fail safe).
                    env.put(name, Rel.UNKNOWN);
                    Rel body = queryExpression(env, depth + 1);
                    expectSym(")");
                    env.put(name, rename(body, colNames));
                    if (acceptSym(",")) {
                        continue;
                    }
                    break;
                }
            }
            Rel left = queryTerm(env, depth);
            boolean setOp = false;
            while (peek().w("UNION") || peek().w("EXCEPT") || peek().w("INTERSECT")) {
                String op = next().v.toUpperCase(Locale.ROOT);
                boolean all = acceptWord("ALL");
                acceptWord("DISTINCT");
                List<Col> savedContext = orderContext;
                orderContext = left.known() ? left.cols() : List.of();
                Rel right = queryTerm(env, depth);
                orderContext = savedContext;
                left = op.equals("EXCEPT") ? left : combine(left, right);
                Rel compared = op.equals("EXCEPT") ? combine(left, right) : left;
                if (op.equals("EXCEPT") && !left.known()) {
                    left = Rel.UNKNOWN;
                }
                setOp = true;
                recheckDeferredOrder(left);
                // UNION (distinct), INTERSECT and EXCEPT compare values, including masked ones.
                if (maskedName != null && !(op.equals("UNION") && all)) {
                    if (!compared.known()) {
                        flag(op + " compares values of unknown origin");
                    } else {
                        for (Col c : compared.cols()) {
                            if (sensitive(c.lin())) {
                                flag(op + (op.equals("UNION") ? "" : "") + " compares masked values");
                            }
                        }
                    }
                }
            }
            if (setOp) {
                orderContext = left.known() ? left.cols() : List.of();
                // ORDER BY / FETCH after the set operation belong to the combined result.
                int d = 0;
                while (!end()) {
                    T x = peek();
                    if (x.sym("(")) {
                        d++;
                    } else if (x.sym(")")) {
                        if (d == 0) {
                            break;
                        }
                        d--;
                    } else if (d == 0 && x.w("ORDER")) {
                        i++;
                        acceptWord("BY");
                        List<T> keys = new ArrayList<>();
                        int kd = 0;
                        while (!end()) {
                            T y = peek();
                            if (y.sym("(")) {
                                kd++;
                            } else if (y.sym(")")) {
                                if (kd == 0) {
                                    break;
                                }
                                kd--;
                            } else if (kd == 0 && y.k() == K.WORD && Set.of("FETCH", "LIMIT", "OFFSET", "FOR", "UNION",
                                    "EXCEPT", "INTERSECT").contains(y.v.toUpperCase(Locale.ROOT))) {
                                break;
                            }
                            keys.add(y);
                            i++;
                        }
                        if (maskedName != null) {
                            Scope empty = new Scope(outer);
                            checkKeyList(keys, empty, env, orderContext, "ORDER BY");
                        }
                        continue;
                    }
                    i++;
                }
                orderContext = null;
            }
            return left;
        }

        List<String> columnNameList() {
            expectSym("(");
            List<String> names = new ArrayList<>();
            while (!peek().sym(")")) {
                if (!peek().id()) {
                    throw new ParseFail("column name expected");
                }
                names.add(next().name());
                if (!acceptSym(",")) {
                    break;
                }
            }
            expectSym(")");
            return names;
        }

        Rel queryTerm(Map<String, Rel> ctes, int depth) {
            if (peek().sym("(")) {
                i++;
                Rel r = queryExpression(ctes, depth + 1);
                expectSym(")");
                return r;
            }
            if (peek().w("VALUES")) {
                return values(ctes);
            }
            if (peek().w("SELECT")) {
                return select(ctes, depth);
            }
            throw new ParseFail("query expected");
        }

        Rel values(Map<String, Rel> ctes) {
            i++;
            List<Col> cols = null;
            boolean first = true;
            while (!end() && !peek().sym(")") && !peek().w("ORDER") && !peek().w("UNION") && !peek().w("EXCEPT")
                    && !peek().w("INTERSECT") && !peek().w("FETCH") && !peek().w("LIMIT")) {
                List<Lin> row = new ArrayList<>();
                if (acceptWord("ROW")) {
                    // ROW(a, b)
                    expectSym("(");
                    row = valueRow(ctes);
                } else if (peek().sym("(")) {
                    i++;
                    row = valueRow(ctes);
                } else {
                    int start = i;
                    while (!end() && !peek().sym(",") && !peek().sym(")")) {
                        i++;
                    }
                    row.add(exprLin(t.subList(start, i), new Scope(null), ctes));
                }
                if (first) {
                    cols = new ArrayList<>();
                    for (int k = 0; k < row.size(); k++) {
                        cols.add(new Col(null, row.get(k)));
                    }
                    first = false;
                } else if (cols.size() == row.size()) {
                    for (int k = 0; k < row.size(); k++) {
                        cols.set(k, new Col(cols.get(k).name(), cols.get(k).lin().plus(row.get(k))));
                    }
                } else {
                    return Rel.UNKNOWN;
                }
                if (!acceptSym(",")) {
                    break;
                }
            }
            return cols == null ? Rel.UNKNOWN : new Rel(cols);
        }

        List<Lin> valueRow(Map<String, Rel> ctes) {
            List<Lin> row = new ArrayList<>();
            int start = i;
            int depth = 0;
            while (!end()) {
                if (peek().sym("(")) {
                    depth++;
                } else if (peek().sym(")")) {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                } else if (depth == 0 && peek().sym(",")) {
                    row.add(exprLin(t.subList(start, i), new Scope(null), ctes));
                    i++;
                    start = i;
                    continue;
                }
                i++;
            }
            row.add(exprLin(t.subList(start, i), new Scope(null), ctes));
            expectSym(")");
            return row;
        }

        Rel select(Map<String, Rel> ctes, int depth) {
            i++; // SELECT
            acceptWord("ALL");
            boolean distinctSeen = acceptWord("DISTINCT");
            // select list
            List<int[]> items = new ArrayList<>();
            int start = i;
            int d = 0;
            while (!end()) {
                T x = peek();
                if (x.sym("(")) {
                    d++;
                } else if (x.sym(")")) {
                    if (d == 0) {
                        break;
                    }
                    d--;
                } else if (d == 0 && x.sym(",")) {
                    items.add(new int[] {start, i});
                    i++;
                    start = i;
                    continue;
                } else if (d == 0 && x.w("FROM")) {
                    break;
                }
                i++;
            }
            items.add(new int[] {start, i});

            Scope scope = new Scope(outer);
            boolean sawFrom = false;
            boolean distinct = distinctSeen;
            if (acceptWord("FROM")) {
                sawFrom = true;
                fromClause(scope, ctes, depth);
            }
            // Output columns, computed before the remaining clauses because ORDER BY and GROUP BY
            // may refer to select-list aliases or ordinal positions.
            List<Col> out = new ArrayList<>();
            for (int[] it : items) {
                List<T> item = t.subList(it[0], it[1]);
                if (item.isEmpty()) {
                    return Rel.UNKNOWN;
                }
                // star
                if (item.size() == 1 && item.get(0).sym("*")) {
                    if (!sawFrom) {
                        return Rel.UNKNOWN;
                    }
                    for (Source s : scope.sources) {
                        if (!s.rel().known()) {
                            return Rel.UNKNOWN;
                        }
                        out.addAll(s.rel().cols());
                    }
                    continue;
                }
                if (item.size() == 3 && item.get(0).id() && item.get(1).sym(".") && item.get(2).sym("*")) {
                    Source s = findSource(scope, item.get(0).name());
                    if (s == null || !s.rel().known()) {
                        return Rel.UNKNOWN;
                    }
                    out.addAll(s.rel().cols());
                    continue;
                }
                if (item.size() == 5 && item.get(0).id() && item.get(1).sym(".") && item.get(2).id()
                        && item.get(3).sym(".") && item.get(4).sym("*")) {
                    Source s = findSource(scope, item.get(2).name());
                    if (s == null || !s.rel().known()) {
                        return Rel.UNKNOWN;
                    }
                    out.addAll(s.rel().cols());
                    continue;
                }
                Lin lin = exprLin(item, scope, ctes);
                out.add(new Col(outputName(item), lin));
            }
            scope.outputs = out;

            if (maskedName != null) {
                if (distinct) {
                    for (Col c : out) {
                        if (sensitive(c.lin())) {
                            flag("SELECT DISTINCT eliminates duplicates by masked values");
                        }
                    }
                }
                for (int[] it : items) {
                    checkSelectItemConstructs(t.subList(it[0], it[1]), scope, ctes);
                }
                checkClauses(scope, ctes, out, depth);
            } else {
                skipToQueryEnd();
            }
            return new Rel(out);
        }

        void skipToQueryEnd() {
            int d = 0;
            while (!end()) {
                T x = peek();
                if (x.sym("(")) {
                    d++;
                } else if (x.sym(")")) {
                    if (d == 0) {
                        return;
                    }
                    d--;
                } else if (d == 0 && (x.w("UNION") || x.w("EXCEPT") || x.w("INTERSECT"))) {
                    return;
                }
                i++;
            }
        }

        void fromClause(Scope scope, Map<String, Rel> ctes, int depth) {
            tableRef(scope, ctes, depth);
            while (true) {
                boolean naturalJoin = false;
                if (acceptSym(",")) {
                    acceptWord("LATERAL");
                    tableRef(scope, ctes, depth);
                    continue;
                }
                boolean join = false;
                if (peek().w("JOIN")) {
                    join = true;
                } else if (peek().w("NATURAL")) {
                    join = true;
                    naturalJoin = true;
                } else if ((peek().w("INNER") || peek().w("LEFT") || peek().w("RIGHT") || peek().w("FULL")
                        || peek().w("CROSS") || peek().w("OUTER") || peek().w("EXCEPTION"))
                        && (peek(1).w("JOIN") || peek(1).w("OUTER") || peek(1).w("EXCEPTION"))) {
                    join = true;
                }
                if (!join) {
                    return;
                }
                while (!peek().w("JOIN")) {
                    i++;
                }
                i++; // JOIN
                acceptWord("LATERAL");
                tableRef(scope, ctes, depth);
                // join condition
                if (acceptWord("ON")) {
                    int start = i;
                    int d = 0;
                    while (!end()) {
                        T x = peek();
                        if (x.sym("(")) {
                            d++;
                        } else if (x.sym(")")) {
                            if (d == 0) {
                                break;
                            }
                            d--;
                        } else if (d == 0 && (x.sym(",") || x.w("JOIN") || x.w("INNER") || x.w("LEFT")
                                || x.w("RIGHT") || x.w("FULL") || x.w("CROSS") || x.w("NATURAL") || x.w("WHERE")
                                || x.w("GROUP") || x.w("HAVING") || x.w("ORDER") || x.w("UNION") || x.w("EXCEPT")
                                || x.w("INTERSECT") || x.w("FETCH") || x.w("LIMIT") || x.w("OFFSET"))) {
                            break;
                        }
                        i++;
                    }
                    if (maskedName != null && sensitive(exprLin(t.subList(start, i), scope, ctes))) {
                        flag("a JOIN condition uses a masked column");
                    }
                    if (d == 0 && !end() && peek().sym(")")) {
                        return;
                    }
                } else if (acceptWord("USING")) {
                    expectSym("(");
                    while (!peek().sym(")")) {
                        T x = next();
                        if (maskedName != null && x.id() && sensitive(resolve(scope, null, x.name()))) {
                            flag("JOIN USING uses a masked column");
                        }
                    }
                    expectSym(")");
                } else if (naturalJoin && maskedName != null) {
                    checkNaturalJoin(scope);
                }
            }
        }

        void tableRef(Scope scope, Map<String, Rel> ctes, int depth) {
            acceptWord("LATERAL");
            if (peek().sym("(")) {
                int close = matchingParen(i);
                T second = peek(1);
                if (second.w("SELECT") || second.w("WITH") || second.w("VALUES") || second.sym("(")) {
                    i++;
                    Rel r = queryExpression(ctes, depth + 1);
                    expectSym(")");
                    String alias = alias();
                    List<String> colNames = peek().sym("(") ? columnNameList() : null;
                    scope.sources.add(new Source(alias == null ? null : alias.toUpperCase(Locale.ROOT), rename(r, colNames)));
                    return;
                }
                // parenthesized join
                i++;
                fromClause(scope, ctes, depth);
                expectSym(")");
                // optional alias after parenthesized join is unusual; ignore simple alias
                alias();
                if (close < 0) {
                    throw new ParseFail("unreachable");
                }
                return;
            }
            if (peek().w("TABLE") && peek(1).sym("(")) {
                // TABLE(function(...)): shape unknown
                i++;
                int close = matchingParen(i);
                i = close + 1;
                String alias = alias();
                List<String> colNames = peek().sym("(") ? columnNameList() : null;
                scope.sources.add(new Source(alias, unknownRel(colNames)));
                return;
            }
            if (peek().w("UNNEST")) {
                int close = matchingParen(i + 1);
                i = close + 1;
                acceptWord("WITH");
                acceptWord("ORDINALITY");
                String alias = alias();
                List<String> colNames = peek().sym("(") ? columnNameList() : null;
                scope.sources.add(new Source(alias, unknownRel(colNames)));
                return;
            }
            if (!peek().id()) {
                throw new ParseFail("table expected");
            }
            String first = next().name();
            String schema = null;
            String table = first;
            if (peek().sym(".") && peek(1).id()) {
                i++;
                schema = first;
                table = next().name();
            }
            // table function call
            if (peek().sym("(")) {
                int close = matchingParen(i);
                i = close + 1;
                String alias = alias();
                List<String> colNames = peek().sym("(") ? columnNameList() : null;
                scope.sources.add(new Source(alias, unknownRel(colNames)));
                return;
            }
            String alias = alias();
            List<String> colNames = peek().sym("(") ? columnNameList() : null;
            String qualifier = alias != null ? alias : table;
            Rel rel;
            String cteKey = table.toUpperCase(Locale.ROOT);
            if (schema == null && ctes.containsKey(cteKey)) {
                rel = ctes.get(cteKey);
            } else {
                rel = baseRelation(schema, table);
            }
            scope.sources.add(new Source(qualifier.toUpperCase(Locale.ROOT), rename(rel, colNames)));
        }


        // ------------------------------------------------------------ inference checks

        @SuppressWarnings("unchecked")
        void recheckDeferredOrder(Rel combined) {
            for (Object[] d : deferredOrder) {
                List<Col> ctx = combined.known() ? combined.cols() : List.of();
                checkKeyList((List<T>) d[0], (Scope) d[1], (Map<String, Rel>) d[2], ctx, "ORDER BY");
            }
            deferredOrder.clear();
        }

        private static final Set<String> CLAUSE_START = Set.of(
                "WHERE", "GROUP", "HAVING", "WINDOW", "QUALIFY", "ORDER", "UNION", "EXCEPT", "INTERSECT",
                "FETCH", "LIMIT", "OFFSET", "FOR");

        boolean atClauseBoundary() {
            T x = peek();
            return x.k() == K.WORD && CLAUSE_START.contains(x.v.toUpperCase(Locale.ROOT));
        }

        /** Collects tokens of the current clause until the next clause keyword at depth 0 or the query end. */
        List<T> clauseTokens() {
            int start = i;
            int d = 0;
            while (!end()) {
                T x = peek();
                if (x.sym("(")) {
                    d++;
                } else if (x.sym(")")) {
                    if (d == 0) {
                        break;
                    }
                    d--;
                } else if (d == 0 && atClauseBoundary()) {
                    break;
                }
                i++;
            }
            return t.subList(start, i);
        }

        /** Consumes the rest of this query block like {@link #skipToQueryEnd}, checking each clause. */
        void checkClauses(Scope scope, Map<String, Rel> ctes, List<Col> out, int depth) {
            int d = 0;
            while (!end()) {
                T x = peek();
                if (x.sym("(")) {
                    d++;
                    i++;
                    continue;
                } else if (x.sym(")")) {
                    if (d == 0) {
                        return;
                    }
                    d--;
                    i++;
                    continue;
                }
                if (d == 0 && x.k() == K.WORD) {
                    String w = x.v.toUpperCase(Locale.ROOT);
                    if (w.equals("UNION") || w.equals("EXCEPT") || w.equals("INTERSECT")) {
                        return;
                    }
                    if (w.equals("WHERE") || w.equals("HAVING") || w.equals("QUALIFY")) {
                        i++;
                        List<T> e = clauseTokens();
                        if (sensitive(exprLin(e, scope, ctes))) {
                            flag(w + " uses a masked column");
                        }
                        continue;
                    }
                    if (w.equals("GROUP")) {
                        i++;
                        acceptWord("BY");
                        checkKeyList(clauseTokens(), scope, ctes, out, "GROUP BY");
                        continue;
                    }
                    if (w.equals("ORDER")) {
                        i++;
                        acceptWord("BY");
                        List<T> keys = clauseTokens();
                        List<Col> ctx = orderContext != null ? orderContext : out;
                        checkKeyList(keys, scope, ctes, ctx, "ORDER BY");
                        if (orderContext != null) {
                            deferredOrder.add(new Object[] {keys, scope, ctes});
                        }
                        continue;
                    }
                    if (w.equals("WINDOW")) {
                        i++;
                        List<T> e = clauseTokens();
                        if (sensitive(exprLin(e, scope, ctes))) {
                            flag("a WINDOW specification uses a masked column");
                        }
                        continue;
                    }
                }
                i++;
            }
        }

        /** Splits a key list on top-level commas and checks every key, resolving ordinals and aliases. */
        void checkKeyList(List<T> e, Scope scope, Map<String, Rel> ctes, List<Col> out, String clause) {
            int start = 0;
            int d = 0;
            for (int k = 0; k <= e.size(); k++) {
                if (k < e.size()) {
                    T x = e.get(k);
                    if (x.sym("(")) {
                        d++;
                    } else if (x.sym(")")) {
                        d--;
                    }
                    if (!(d == 0 && x.sym(","))) {
                        continue;
                    }
                }
                checkKey(e.subList(start, k), scope, ctes, out, clause);
                start = k + 1;
            }
        }

        void checkKey(List<T> key, Scope scope, Map<String, Rel> ctes, List<Col> out, String clause) {
            List<T> k = new ArrayList<>(key);
            // Drop ordering options.
            while (!k.isEmpty()) {
                T last = k.get(k.size() - 1);
                if (last.w("ASC") || last.w("DESC") || last.w("NULLS") || last.w("FIRST") || last.w("LAST")) {
                    k.remove(k.size() - 1);
                } else {
                    break;
                }
            }
            if (k.isEmpty()) {
                return;
            }
            if (k.size() == 1 && k.get(0).k() == K.NUM && k.get(0).v.matches("[0-9]+")) {
                int pos = Integer.parseInt(k.get(0).v());
                if (pos < 1 || pos > out.size()) {
                    flag(clause + " uses an ordinal position that cannot be resolved");
                } else if (sensitive(out.get(pos - 1).lin())) {
                    flag(clause + " uses a masked column by ordinal position");
                }
                return;
            }
            if (k.size() == 1 && k.get(0).id()) {
                String n = k.get(0).name();
                for (Col c : out) {
                    if (c.name() != null && c.name().equalsIgnoreCase(n) && sensitive(c.lin())) {
                        flag(clause + " uses an alias of a masked column");
                    }
                }
            }
            if (sensitive(exprLin(k, scope, ctes))) {
                flag(clause + " uses a masked column");
            }
        }

        /** Checks window specifications, aggregate ORDER BY / DISTINCT and nested queries in a select item. */
        void checkSelectItemConstructs(List<T> item, Scope scope, Map<String, Rel> ctes) {
            for (int k = 0; k < item.size(); k++) {
                T x = item.get(k);
                if (x.sym("(") && k + 1 < item.size() && (item.get(k + 1).w("SELECT") || item.get(k + 1).w("WITH"))) {
                    int d = 0;
                    int close = -1;
                    for (int j = k; j < item.size(); j++) {
                        if (item.get(j).sym("(")) {
                            d++;
                        } else if (item.get(j).sym(")")) {
                            d--;
                            if (d == 0) {
                                close = j;
                                break;
                            }
                        }
                    }
                    if (close < 0) {
                        flag("a subquery could not be analyzed");
                        return;
                    }
                    try {
                        P p = new P(new ArrayList<>(item.subList(k + 1, close)), scope);
                        p.queryExpression(ctes, 1);
                    } catch (RuntimeException ex) {
                        flag("a subquery could not be analyzed");
                    }
                    k = close;
                    continue;
                }
                if (x.w("OVER") && k + 1 < item.size()) {
                    if (item.get(k + 1).sym("(")) {
                        int d = 0;
                        int close = k + 1;
                        for (int j = k + 1; j < item.size(); j++) {
                            if (item.get(j).sym("(")) {
                                d++;
                            } else if (item.get(j).sym(")")) {
                                d--;
                                if (d == 0) {
                                    close = j;
                                    break;
                                }
                            }
                        }
                        if (sensitive(exprLin(item.subList(k + 2, close), scope, ctes))) {
                            flag("a window specification uses a masked column");
                        }
                        k = close;
                    } else if (item.get(k + 1).id()) {
                        // Named window: its definition is checked in the WINDOW clause; be conservative
                        // only if the name cannot be found there. Checked separately below.
                        namedWindowRefs.add(item.get(k + 1).name());
                    }
                    continue;
                }
                if (x.w("DISTINCT") && k > 0 && item.get(k - 1).sym("(")) {
                    // aggregate DISTINCT: compare argument values
                    int d = 0;
                    int end = item.size();
                    for (int j = k + 1; j < item.size(); j++) {
                        T y = item.get(j);
                        if (y.sym("(")) {
                            d++;
                        } else if (y.sym(")")) {
                            if (d == 0) {
                                end = j;
                                break;
                            }
                            d--;
                        }
                    }
                    if (sensitive(exprLin(item.subList(k + 1, end), scope, ctes))) {
                        flag("DISTINCT inside an aggregate compares masked values");
                    }
                }
                if (x.w("FILTER") && k + 1 < item.size() && item.get(k + 1).sym("(")) {
                    int d = 0;
                    int close = item.size();
                    for (int j = k + 1; j < item.size(); j++) {
                        if (item.get(j).sym("(")) {
                            d++;
                        } else if (item.get(j).sym(")")) {
                            d--;
                            if (d == 0) {
                                close = j;
                                break;
                            }
                        }
                    }
                    if (sensitive(exprLin(item.subList(k + 2, close), scope, ctes))) {
                        flag("an aggregate FILTER uses a masked column");
                    }
                }
            }
        }

        void checkNaturalJoin(Scope scope) {
            if (scope.sources.size() < 2) {
                flag("a NATURAL JOIN could not be analyzed");
                return;
            }
            Source right = scope.sources.get(scope.sources.size() - 1);
            if (!right.rel().known()) {
                flag("a NATURAL JOIN could not be analyzed");
                return;
            }
            for (int s = 0; s < scope.sources.size() - 1; s++) {
                Rel left = scope.sources.get(s).rel();
                if (!left.known()) {
                    flag("a NATURAL JOIN could not be analyzed");
                    return;
                }
                for (Col a : left.cols()) {
                    for (Col b : right.rel().cols()) {
                        if (a.name() != null && a.name().equalsIgnoreCase(b.name())
                                && (sensitive(a.lin()) || sensitive(b.lin()))) {
                            flag("a NATURAL JOIN uses a masked column");
                        }
                    }
                }
            }
        }

        /** Optional correlation name, with or without AS. Returns null when absent. */
        String alias() {
            if (acceptWord("AS")) {
                if (!peek().id()) {
                    throw new ParseFail("alias expected");
                }
                return next().name();
            }
            if (peek().k() == K.QID) {
                return next().name();
            }
            if (peek().k() == K.WORD && !CLAUSE_WORDS.contains(peek().v.toUpperCase(Locale.ROOT))) {
                return next().name();
            }
            return null;
        }
    }

    private static Rel unknownRel(List<String> colNames) {
        if (colNames == null) {
            return Rel.UNKNOWN;
        }
        List<Col> cols = new ArrayList<>();
        for (String n : colNames) {
            cols.add(new Col(n, Lin.UNKNOWN));
        }
        return new Rel(cols);
    }

    private static Rel rename(Rel rel, List<String> names) {
        if (names == null) {
            return rel;
        }
        if (!rel.known() || rel.cols().size() != names.size()) {
            return unknownRel(names);
        }
        List<Col> cols = new ArrayList<>();
        for (int k = 0; k < names.size(); k++) {
            cols.add(new Col(names.get(k), rel.cols().get(k).lin()));
        }
        return new Rel(cols);
    }

    private static Rel combine(Rel a, Rel b) {
        if (!a.known() || !b.known() || a.cols().size() != b.cols().size()) {
            if (a.known() && !b.known()) {
                List<Col> cols = new ArrayList<>();
                for (Col c : a.cols()) {
                    cols.add(new Col(c.name(), Lin.UNKNOWN));
                }
                return new Rel(cols);
            }
            return Rel.UNKNOWN;
        }
        List<Col> cols = new ArrayList<>();
        for (int k = 0; k < a.cols().size(); k++) {
            cols.add(new Col(a.cols().get(k).name(), a.cols().get(k).lin().plus(b.cols().get(k).lin())));
        }
        return new Rel(cols);
    }

    private static Source findSource(Scope scope, String qualifier) {
        String q = qualifier.toUpperCase(Locale.ROOT);
        for (Scope s = scope; s != null; s = s.parent) {
            for (Source src : s.sources) {
                if (src.qualifier() != null && src.qualifier().equalsIgnoreCase(q)) {
                    return src;
                }
            }
        }
        return null;
    }

    /** Resolves a table or view reference to its output columns. */
    private Rel baseRelation(String schema, String table) {
        if (schema == null) {
            return Rel.UNKNOWN;
        }
        String sch = schema.toUpperCase(Locale.ROOT);
        String tbl = table.toUpperCase(Locale.ROOT);
        String kind = catalog.kind(sch, tbl);
        if ("TABLE".equals(kind)) {
            List<String> cols = catalog.columns(sch, tbl);
            if (cols == null) {
                return Rel.UNKNOWN;
            }
            List<Col> out = new ArrayList<>();
            for (String c : cols) {
                out.add(new Col(c, Lin.of(c)));
            }
            return new Rel(out);
        }
        if ("VIEW".equals(kind)) {
            String key = sch + "." + tbl;
            if (catalog.views.containsKey(key)) {
                return catalog.views.get(key);
            }
            if (!catalog.resolving.add(key) || catalog.resolving.size() > 10) {
                return Rel.UNKNOWN;
            }
            Rel rel = Rel.UNKNOWN;
            try {
                String def = catalog.viewDefinition(sch, tbl);
                if (def != null) {
                    try {
                        List<T> vt = tokenize(def);
                        // Strip a leading CREATE [OR REPLACE] VIEW ... AS if present.
                        int start = 0;
                        if (!vt.isEmpty() && vt.get(0).w("CREATE")) {
                            for (int k = 0; k < vt.size(); k++) {
                                if (vt.get(k).w("AS")) {
                                    start = k + 1;
                                    break;
                                }
                            }
                        }
                        P p = new P(new ArrayList<>(vt.subList(start, vt.size())));
                        rel = p.queryExpression(new HashMap<>(), 0);
                        if (!p.end()) {
                            rel = Rel.UNKNOWN;
                        }
                    } catch (RuntimeException e) {
                        rel = Rel.UNKNOWN;
                    }
                }
            } finally {
                catalog.resolving.remove(key);
            }
            if (!rel.known()) {
                flag("the definition of view " + key + " cannot be read or analyzed");
            }
            catalog.views.put(key, rel);
            return rel;
        }
        return Rel.UNKNOWN;
    }

    /** Output name of a select item: explicit alias, otherwise a plain column reference's name. */
    private static String outputName(List<T> item) {
        int n = item.size();
        if (n >= 2 && item.get(n - 1).id()) {
            T prev = item.get(n - 2);
            if (prev.w("AS")) {
                return item.get(n - 1).name();
            }
            if (n >= 2 && !prev.sym(".") && (prev.id() || prev.sym(")") || prev.k() == K.STR || prev.k() == K.NUM)
                    && !(item.get(n - 1).k() == K.WORD && EXPR_KEYWORDS.contains(item.get(n - 1).v.toUpperCase(Locale.ROOT)))) {
                return item.get(n - 1).name();
            }
        }
        if (n == 1 && item.get(0).id()) {
            return item.get(0).name();
        }
        if (n == 3 && item.get(0).id() && item.get(1).sym(".") && item.get(2).id()) {
            return item.get(2).name();
        }
        return null;
    }

    /**
     * Lineage of an expression: every column reference it contains, resolved in {@code scope}, plus
     * the outputs of scalar subqueries. Predicate subqueries (EXISTS, IN, comparisons) are included
     * too, which can only over-mask.
     */
    private Lin exprLin(List<T> e, Scope scope, Map<String, Rel> ctes) {
        Lin lin = Lin.EMPTY;
        for (int k = 0; k < e.size(); k++) {
            T x = e.get(k);
            if (x.sym("(") && k + 1 < e.size() && (e.get(k + 1).w("SELECT") || e.get(k + 1).w("WITH"))) {
                int depth = 0;
                int close = -1;
                for (int j = k; j < e.size(); j++) {
                    if (e.get(j).sym("(")) {
                        depth++;
                    } else if (e.get(j).sym(")")) {
                        depth--;
                        if (depth == 0) {
                            close = j;
                            break;
                        }
                    }
                }
                if (close < 0) {
                    return Lin.UNKNOWN;
                }
                Rel sub;
                try {
                    P p = new P(new ArrayList<>(e.subList(k + 1, close)), scope);
                    sub = p.queryExpression(ctes, 1);
                } catch (RuntimeException ex) {
                    sub = Rel.UNKNOWN;
                }
                if (!sub.known()) {
                    lin = lin.plus(Lin.UNKNOWN);
                } else {
                    for (Col c : sub.cols()) {
                        lin = lin.plus(c.lin());
                    }
                }
                k = close;
                continue;
            }
            if (x.sym(":") && k + 1 < e.size() && e.get(k + 1).id()) {
                k++; // named parameter
                continue;
            }
            if (!x.id()) {
                continue;
            }
            String upper = x.v.toUpperCase(Locale.ROOT);
            boolean nextParen = k + 1 < e.size() && e.get(k + 1).sym("(");
            if (x.k() == K.WORD && nextParen) {
                continue; // function name
            }
            if (x.k() == K.WORD && EXPR_KEYWORDS.contains(upper)) {
                continue;
            }
            // qualified reference?
            if (k + 2 < e.size() && e.get(k + 1).sym(".") && e.get(k + 2).id()) {
                String qualifier = x.name();
                String col = e.get(k + 2).name();
                if (k + 4 < e.size() && e.get(k + 3).sym(".") && e.get(k + 4).id()) {
                    qualifier = col;
                    col = e.get(k + 4).name();
                    k += 4;
                } else {
                    k += 2;
                }
                lin = lin.plus(resolve(scope, qualifier, col));
                continue;
            }
            if (k > 0 && e.get(k - 1).sym(".")) {
                continue; // already consumed as part of a qualified name
            }
            if (x.k() == K.WORD && TYPE_WORDS.contains(upper) && k > 0 && e.get(k - 1).w("AS")) {
                continue; // CAST target type
            }
            lin = lin.plus(resolve(scope, null, x.name()));
        }
        return lin;
    }

    private Lin resolve(Scope scope, String qualifier, String col) {
        if (qualifier != null) {
            Source s = findSource(scope, qualifier);
            if (s == null) {
                // Unknown qualifier: fail safe unless the name itself is decisive.
                return Lin.of(col).plus(scopeHasUnknown(scope) ? Lin.UNKNOWN : Lin.EMPTY);
            }
            return columnOf(s.rel(), col);
        }
        Lin found = null;
        boolean unknownSource = false;
        for (Scope s = scope; s != null; s = s.parent) {
            for (Source src : s.sources) {
                if (!src.rel().known()) {
                    unknownSource = true;
                    continue;
                }
                for (Col c : src.rel().cols()) {
                    if (c.name() != null && c.name().equalsIgnoreCase(col)) {
                        found = found == null ? c.lin() : found.plus(c.lin());
                    }
                }
            }
            if (found != null) {
                break;
            }
        }
        if (found != null) {
            return unknownSource ? found.plus(Lin.UNKNOWN) : found;
        }
        if (unknownSource) {
            return Lin.of(col).plus(Lin.UNKNOWN);
        }
        // Not a column of any source: a special register, a keyword we do not know, or an alias.
        // Keep its own name so that a masked name is still caught.
        return Lin.of(col);
    }

    private static boolean scopeHasUnknown(Scope scope) {
        for (Scope s = scope; s != null; s = s.parent) {
            for (Source src : s.sources) {
                if (!src.rel().known()) {
                    return true;
                }
            }
        }
        return false;
    }

    private Lin columnOf(Rel rel, String col) {
        if (!rel.known()) {
            return Lin.of(col).plus(Lin.UNKNOWN);
        }
        for (Col c : rel.cols()) {
            if (c.name() != null && c.name().equalsIgnoreCase(col)) {
                return c.lin();
            }
        }
        // Column not found in a known relation: could be a system column or a resolution gap.
        return Lin.of(col);
    }
}
