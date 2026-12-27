# Security model and production checklist

## Layers

1. **Database authority.** The strongest control is outside this server: the IBM i user profile used by
   the server should have only `*USE` / read authority to the allowed libraries and no special
   authorities (`*ALLOBJ`, `*JOBCTL`, `*SECADM`, ...). Everything below is defence in depth.
2. **Read-only connection.** IBM i connections are opened with JT400 `access=read only`. Demo
   connections use an H2 user that only has `SELECT` privileges.
3. **SQL guard** (`SqlGuard`). Token-based validation:
   - one statement only; a trailing semicolon is allowed;
   - the statement must start with `SELECT`, `WITH` or `VALUES`;
   - comments are rejected;
   - data-change, DDL, privilege, transaction and procedural keywords are rejected anywhere in the
     statement, which also blocks writable CTEs and `FINAL TABLE (DELETE ...)`;
   - `QCMDEXC` and a list of state-changing, file and network functions are rejected;
   - string literals and quoted identifiers are tokenized, so they cannot hide keywords or fake them.
4. **Library allowlist.** Schema qualifiers of table references and qualified function calls are
   collected and must be in the allowlist and not blocked. System schemas are always blocked.
   Tables must be qualified unless `allowUnqualified` is enabled.
5. **Resource limits.** Row limit (`setMaxRows`) and query timeout.
6. **Column masking.** Configured column name patterns are replaced with `***` in results. Masking is
   based on column lineage (`ColumnLineage`): every result column is traced back through renames,
   expressions, derived tables, common table expressions, set operations, table column lists and
   views to the base columns it is computed from, and it is masked when any of those source columns
   matches a pattern. Result columns whose origin cannot be determined are masked as well
   (fail-safe).
7. **Inference blocking for masked columns.** Masking hides values in results, but a query could
   still probe them without returning them, for example `WHERE EMAIL LIKE 'a%'`, `ORDER BY EMAIL`
   or a join on a masked column. When masking patterns are configured, `run_query` and named queries
   are analyzed before execution and rejected when a masked column (or a column of unknown origin)
   is used in `WHERE`, `HAVING`, `QUALIFY`, `JOIN ... ON`, `JOIN ... USING`, `NATURAL JOIN`,
   `GROUP BY`, `ORDER BY`, a window specification (`OVER`, `WINDOW`), an aggregate `FILTER`,
   `SELECT DISTINCT`, `COUNT(DISTINCT ...)`, `UNION` without `ALL`, `INTERSECT` or `EXCEPT`.
   The check follows aliases, ordinal positions in `ORDER BY`/`GROUP BY`, derived tables, CTEs,
   subqueries (including correlated references to renamed outer columns), table column lists and
   views, including filters inside view definitions. If the statement or a view definition cannot be
   analyzed, the query is rejected (fail-safe). Masked columns can still be selected; they are
   returned as `***`. Rejections are audited with outcome `rejected`.
8. **Audit log.** Every tool call writes a JSON line with timestamp, tool, outcome (`ok`, `rejected`,
   `error`, `timeout`, `not_found`), SQL, row count and duration.
9. **Secrets.** IBM i credentials come only from environment variables and are never logged; the
   configuration's string representation masks the password.

## Known limitations

- The guard is lexical, not a full Db2 parser. It is intentionally strict and may reject some valid
  read-only queries (for example queries containing comments).
- Inference blocking is based on the same token-based lineage analysis as masking. It is deliberately
  conservative: a query that only mentions a masked column in a filter-like construct is rejected
  even when the use would be harmless, and queries that use unusual syntax the analyzer does not
  understand are rejected while masking is configured.
- Inference blocking does not hide statistical properties that follow from allowed results, for
  example counts of rows grouped by non-masked columns, and it does not prevent timing differences.
- `ORDER BY` on a masked column is rejected even when the masked column is selected, so clients
  cannot ask for rows sorted by masked values.
- View lineage depends on reading the view definition from the catalog (H2 `INFORMATION_SCHEMA.VIEWS`
  in demo mode, `QSYS2.SYSVIEWS` on IBM i). If the definition cannot be read or parsed, every column
  read from that view is masked and, when masking is configured, queries that read the view are
  rejected.
- Table functions, `UNNEST` and other sources whose output columns are not known are treated as
  unknown origin, so their result columns are masked.
- If a statement cannot be analyzed or its analyzed output shape does not match the JDBC result,
  every result column is masked. The analyzer is token-based, like the guard, and intentionally
  conservative; unusual but valid syntax may therefore mask more than strictly necessary.
- Masking is defence in depth. Do not rely on it as the only protection for highly sensitive
  columns; restrict them with column-level authority or views.
- Library detection relies on qualified table names. With `allowUnqualified` enabled, unqualified
  tables resolve through the connection's library list, so keep that list limited to allowed libraries.
- Queries can still read large amounts of allowed data within the row limit; use named queries for
  routine questions.
- The server uses the stdio transport and trusts the local MCP client that launches it.

## Production checklist

- [ ] Create a dedicated IBM i user profile for AI access with read-only authority to specific libraries.
- [ ] Remove `*ALLOBJ` and other special authorities from that profile; disable interactive sign-on if possible.
- [ ] Set `IBMI_MCP_ALLOWED_LIBRARIES` to the minimum set of libraries.
- [ ] Keep `allowUnqualified` disabled.
- [ ] Review masking patterns against the real column names (including local naming conventions).
- [ ] Keep row limits and timeouts small; raise them only when needed.
- [ ] Write the audit log to a file with restricted permissions and review rejected calls.
- [ ] Store credentials in a secret manager and inject them as environment variables.
- [ ] Use TLS to the host servers (`secure: "true"`) when the network is not trusted.
- [ ] Prefer named queries for business questions and expose `run_query` only when needed.
- [ ] Test on a non-production partition first.
- [ ] Review IBM i exit programs / object auditing if you need database-side audit in addition to this log.
