package dev.ibmi.mcp;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lexical guard for ad-hoc and named SQL.
 *
 * <p>The guard is deliberately conservative and works on tokens, not regular expressions over raw
 * text, so string literals and quoted identifiers cannot hide or fake keywords:
 * <ul>
 *   <li>exactly one statement, which must start with {@code SELECT}, {@code WITH} or {@code VALUES};</li>
 *   <li>no comments ({@code --}, {@code /* *}{@code /}), which are a common way to smuggle keywords;</li>
 *   <li>no data-changing, DDL, transaction or procedural keywords anywhere, which also blocks
 *       writable common table expressions such as {@code WITH x AS (DELETE ... RETURNING *)};</li>
 *   <li>no {@code SELECT ... INTO};</li>
 *   <li>no calls to functions that can change state or run commands, most importantly
 *       {@code QCMDEXC} on IBM i;</li>
 *   <li>collects schema qualifiers ({@code SCHEMA.TABLE}) so callers can enforce a library allowlist.</li>
 * </ul>
 *
 * <p>This is defence in depth. It complements, and does not replace, a database user profile that
 * only has read authority.
 */
public final class SqlGuard {

    /** Result of a successful validation. */
    public record Analysis(String sql, Set<String> schemas, Set<String> cteNames) {}

    /** Thrown when SQL is rejected. The message is safe to show to the client. */
    public static final class SqlRejectedException extends RuntimeException {
        public SqlRejectedException(String message) {
            super(message);
        }
    }

    private static final Set<String> ALLOWED_START = Set.of("SELECT", "WITH", "VALUES");

    private static final Set<String> FORBIDDEN_KEYWORDS = Set.of(
            // data change
            "INSERT", "UPDATE", "DELETE", "MERGE", "TRUNCATE", "UPSERT",
            // DDL
            "CREATE", "ALTER", "DROP", "RENAME", "COMMENT", "LABEL", "DECLARE",
            // privileges
            "GRANT", "REVOKE",
            // procedural / commands
            "CALL", "EXECUTE", "EXEC", "BEGIN", "SIGNAL", "RESIGNAL", "PREPARE", "DESCRIBE",
            // transactions and session state
            "COMMIT", "ROLLBACK", "SAVEPOINT", "RELEASE", "LOCK", "UNLOCK", "SET", "CONNECT",
            "DISCONNECT", "HOLD", "FREE", "ALLOCATE", "ASSOCIATE",
            // bulk data movement
            "LOAD", "IMPORT", "EXPORT", "COPY",
            // locking reads
            "EXCLUSIVE", "INTO");

    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "QCMDEXC", "QCMDEXC_COMMAND",
            "GENERATE_SPREADSHEET", "GENERATE_PDF",
            "HTTP_GET", "HTTP_POST", "HTTP_PUT", "HTTP_DELETE", "HTTP_PATCH",
            "HTTPGETBLOB", "HTTPGETCLOB", "HTTPPOSTBLOB", "HTTPPOSTCLOB",
            "HTTPPUTBLOB", "HTTPPUTCLOB", "HTTPDELETEBLOB", "HTTPDELETECLOB",
            "URL_GET", "URL_POST", "URLENCODE",
            "SEND_EMAIL", "SEND_MESSAGE",
            "CHANGE_USER_PROFILE", "SET_SERVER_SBS_ROUTING", "OVERRIDE_QAQQINI",
            "CREATE_TRACE", "END_ALL_JOBS", "END_IDLE_JOBS",
            "LOAD_FILE", "LOAD_PROGRAM",
            "ADD_TRACKED_JOB_QUEUE", "REMOVE_TRACKED_JOB_QUEUE", "CLEAR_TRACKED_JOB_QUEUE",
            "ADD_TRACKED_JOB", "REMOVE_TRACKED_JOB", "CLEAR_TRACKED_JOBS",
            "WLM_SET_CLIENT_INFO", "APPLY_PTF_GROUP",
            "DBLINK", "DBLINK_CONNECT", "DBLINK_EXEC",
            "FILE_READ", "FILE_WRITE", "CSVWRITE", "CSVREAD", "LINK_SCHEMA",
            "SCRIPT", "RUNSCRIPT", "MEMORY_FREE");

    private enum Kind { WORD, QUOTED_ID, STRING, NUMBER, SYMBOL, PARAM }

    private record Token(Kind kind, String text, int depth) {
        boolean word(String w) {
            return kind == Kind.WORD && text.equalsIgnoreCase(w);
        }

        boolean symbol(String s) {
            return kind == Kind.SYMBOL && text.equals(s);
        }

        String upper() {
            return text.toUpperCase(Locale.ROOT);
        }
    }

    private SqlGuard() {}

    /**
     * Validates {@code sql} and returns the statement without a trailing semicolon.
     *
     * @throws SqlRejectedException if the statement is not a safe read-only query
     */
    public static Analysis validate(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new SqlRejectedException("SQL is empty");
        }
        List<Token> tokens = tokenize(sql);

        // Trailing semicolon is allowed; anything after it is a second statement.
        int end = tokens.size();
        if (end > 0 && tokens.get(end - 1).symbol(";")) {
            end--;
        }
        tokens = tokens.subList(0, end);
        for (Token t : tokens) {
            if (t.symbol(";")) {
                throw new SqlRejectedException("Multiple statements are not allowed");
            }
        }
        if (tokens.isEmpty()) {
            throw new SqlRejectedException("SQL is empty");
        }

        Token first = tokens.get(0);
        if (first.kind() != Kind.WORD || !ALLOWED_START.contains(first.upper())) {
            throw new SqlRejectedException("Only read-only queries are allowed (SELECT, WITH ... SELECT or VALUES)");
        }

        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.kind() != Kind.WORD) {
                continue;
            }
            String u = t.upper();
            boolean qualified = i > 0 && tokens.get(i - 1).symbol(".");
            if (!qualified && FORBIDDEN_KEYWORDS.contains(u)) {
                throw new SqlRejectedException("Keyword not allowed in read-only mode: " + u);
            }
            if (FORBIDDEN_FUNCTIONS.contains(u)) {
                throw new SqlRejectedException("Function not allowed: " + u);
            }
        }

        Set<String> ctes = cteNames(tokens);
        Set<String> schemas = schemaQualifiers(tokens, ctes);
        return new Analysis(stripTrailingSemicolon(sql), schemas, ctes);
    }

    private static String stripTrailingSemicolon(String sql) {
        String s = sql.strip();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).strip();
        }
        return s;
    }

    /** Names introduced by WITH clauses: WITH a AS (...), b (c1, c2) AS (...). */
    private static Set<String> cteNames(List<Token> t) {
        Set<String> names = new LinkedHashSet<>();
        if (!t.get(0).word("WITH")) {
            return names;
        }
        int i = 1;
        if (i < t.size() && t.get(i).word("RECURSIVE")) {
            i++;
        }
        while (i < t.size()) {
            Token name = t.get(i);
            if (name.kind() != Kind.WORD && name.kind() != Kind.QUOTED_ID) {
                break;
            }
            names.add(name.kind() == Kind.WORD ? name.upper() : name.text());
            i++;
            if (i < t.size() && t.get(i).symbol("(")) {
                int depth = name.depth();
                i++;
                while (i < t.size() && !(t.get(i).symbol(")") && t.get(i).depth() == depth)) {
                    i++;
                }
                i++;
            }
            if (i < t.size() && t.get(i).word("AS")) {
                i++;
            }
            if (i < t.size() && t.get(i).symbol("(")) {
                int depth = t.get(i).depth();
                i++;
                while (i < t.size() && !(t.get(i).symbol(")") && t.get(i).depth() == depth)) {
                    i++;
                }
                i++;
            }
            if (i < t.size() && t.get(i).symbol(",")) {
                i++;
                continue;
            }
            break;
        }
        return names;
    }

    private static final Set<String> TABLE_INTRODUCERS = Set.of("FROM", "JOIN", "TABLE");
    private static final Set<String> CLAUSE_ENDS = Set.of(
            "WHERE", "GROUP", "HAVING", "ORDER", "UNION", "EXCEPT", "INTERSECT", "ON", "FETCH", "LIMIT",
            "OFFSET", "FOR", "WITH", "SELECT", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "OUTER",
            "EXCEPTION", "WINDOW", "QUALIFY");

    /**
     * Schema qualifiers of table references (after FROM, JOIN, TABLE and comma-separated lists in FROM)
     * and of qualified function calls ({@code QSYS2.QCMDEXC(...)}). Column qualifiers such as
     * {@code c.NAME} or {@code DEMOAPP.CUSTOMERS.NAME} are not schemas and are ignored, unless the
     * qualifier itself is a blocked system schema.
     */
    private static Set<String> schemaQualifiers(List<Token> t, Set<String> ctes) {
        Set<String> schemas = new LinkedHashSet<>();
        boolean[] tablePos = new boolean[t.size()];
        for (int i = 0; i < t.size(); i++) {
            Token tok = t.get(i);
            if (tok.kind() != Kind.WORD || !TABLE_INTRODUCERS.contains(tok.upper())) {
                continue;
            }
            boolean inFrom = tok.word("FROM");
            int j = i + 1;
            boolean expectTable = true;
            while (j < t.size()) {
                Token x = t.get(j);
                if (x.depth() < tok.depth()) {
                    break;
                }
                if (x.depth() == tok.depth() && x.kind() == Kind.WORD && CLAUSE_ENDS.contains(x.upper())
                        && !(x.word("TABLE"))) {
                    break;
                }
                if (expectTable && x.depth() == tok.depth()) {
                    if (x.symbol("(")) {
                        // derived table or nested join; scan inside separately
                        expectTable = false;
                        j++;
                        continue;
                    }
                    if (isIdent(x)) {
                        tablePos[j] = true;
                        expectTable = false;
                        j++;
                        continue;
                    }
                }
                if (x.depth() == tok.depth() && x.symbol(",") && inFrom) {
                    expectTable = true;
                }
                j++;
            }
        }
        for (int i = 0; i + 2 < t.size(); i++) {
            Token a = t.get(i);
            if (!isIdent(a) || !t.get(i + 1).symbol(".") || t.get(i + 1).depth() != a.depth()) {
                continue;
            }
            Token b = t.get(i + 2);
            if (!isIdent(b) || b.depth() != a.depth()) {
                continue;
            }
            if (i >= 2 && t.get(i - 1).symbol(".") && t.get(i - 2).depth() == a.depth()) {
                continue; // middle part of a three-part name
            }
            boolean call = i + 3 < t.size() && t.get(i + 3).symbol("(") && t.get(i + 3).depth() == a.depth();
            String name = a.kind() == Kind.WORD ? a.upper() : a.text();
            if (a.kind() == Kind.WORD && ctes.contains(name)) {
                continue;
            }
            if (tablePos[i] || call || ServerConfig.DEFAULT_BLOCKED.contains(name.toUpperCase(Locale.ROOT))) {
                schemas.add(name);
            }
        }
        return schemas;
    }

    private static boolean isIdent(Token t) {
        return t.kind() == Kind.WORD || t.kind() == Kind.QUOTED_ID;
    }

    private static List<Token> tokenize(String sql) {
        List<Token> out = new ArrayList<>();
        int depth = 0;
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                throw new SqlRejectedException("SQL comments are not allowed");
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                throw new SqlRejectedException("SQL comments are not allowed");
            }
            if (c == '\'') {
                int j = i + 1;
                while (true) {
                    if (j >= n) {
                        throw new SqlRejectedException("Unterminated string literal");
                    }
                    if (sql.charAt(j) == '\'') {
                        if (j + 1 < n && sql.charAt(j + 1) == '\'') {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                out.add(new Token(Kind.STRING, sql.substring(i + 1, j), depth));
                i = j + 1;
                continue;
            }
            if (c == '"') {
                int j = i + 1;
                StringBuilder sb = new StringBuilder();
                while (true) {
                    if (j >= n) {
                        throw new SqlRejectedException("Unterminated quoted identifier");
                    }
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
                out.add(new Token(Kind.QUOTED_ID, sb.toString(), depth));
                i = j + 1;
                continue;
            }
            if (c == '?') {
                out.add(new Token(Kind.PARAM, "?", depth));
                i++;
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '#' || c == '$' || c == '@') {
                int j = i + 1;
                while (j < n) {
                    char d = sql.charAt(j);
                    if (Character.isLetterOrDigit(d) || d == '_' || d == '#' || d == '$' || d == '@') {
                        j++;
                    } else {
                        break;
                    }
                }
                out.add(new Token(Kind.WORD, sql.substring(i, j), depth));
                i = j;
                continue;
            }
            if (Character.isDigit(c)) {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '.')) {
                    j++;
                }
                out.add(new Token(Kind.NUMBER, sql.substring(i, j), depth));
                i = j;
                continue;
            }
            if (c == '(') {
                out.add(new Token(Kind.SYMBOL, "(", depth));
                depth++;
                i++;
                continue;
            }
            if (c == ')') {
                depth--;
                if (depth < 0) {
                    throw new SqlRejectedException("Unbalanced parentheses");
                }
                out.add(new Token(Kind.SYMBOL, ")", depth));
                i++;
                continue;
            }
            if (c == ';') {
                out.add(new Token(Kind.SYMBOL, ";", depth));
                i++;
                continue;
            }
            // Two-character operators
            if (i + 1 < n) {
                String two = sql.substring(i, i + 2);
                if (two.equals("||") || two.equals("<>") || two.equals("<=") || two.equals(">=")
                        || two.equals("!=") || two.equals("=>") || two.equals("**")) {
                    out.add(new Token(Kind.SYMBOL, two, depth));
                    i += 2;
                    continue;
                }
            }
            out.add(new Token(Kind.SYMBOL, String.valueOf(c), depth));
            i++;
        }
        if (depth != 0) {
            throw new SqlRejectedException("Unbalanced parentheses");
        }
        return out;
    }
}
