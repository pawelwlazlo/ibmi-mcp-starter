# IBM i MCP Starter

A safe, **read-only** [Model Context Protocol](https://modelcontextprotocol.io) server that lets AI clients
(Claude Desktop, Cursor, MCP Inspector and others) explore and query **IBM i / Db2 for i** data.

It runs **out of the box without an IBM i**: the default *demo mode* serves a synthetic ERP-style
database (library `DEMOAPP`) from an embedded H2 database. Switching to a real IBM i is a matter of
configuration and uses the IBM JT400 JDBC driver.

> Status: starter / showcase, version 0.1.0. Review [docs/security.md](docs/security.md) before pointing it at production data.

## Why this starter

Giving an AI agent SQL access to a production IBM i is useful and risky. This project shows a small,
auditable set of controls that should sit between the model and Db2 for i:

| Control | Default |
| --- | --- |
| Read-only SQL only | Only a single `SELECT`, `WITH ... SELECT` or `VALUES` statement is accepted |
| Statement stacking and comments | Rejected (`;` inside the statement, `--`, `/* */`) |
| Data-changing CTEs, `SELECT ... INTO`, `FOR UPDATE` | Rejected by keyword scan on tokens (string literals cannot hide or fake keywords) |
| Command execution | `QCMDEXC` and other state-changing or network functions are rejected |
| Library allowlist | Only configured libraries can be read; system schemas (`QSYS2`, `SYSIBM`, `QSYS`, ...) are blocked |
| Qualified names required | Tables must be written as `LIBRARY.TABLE` unless `allowUnqualified` is enabled |
| Row limit | 100 rows by default, hard cap enforced with `Statement.setMaxRows` |
| Query timeout | 15 seconds by default |
| Column masking | Columns matching patterns such as `*EMAIL*`, `*PHONE*`, `*SALARY*`, `*PESEL*` are returned as `***`, also when renamed or wrapped in a function, renamed inside a subquery, CTE or view, or combined through `UNION`; result columns of unknown origin are masked too |
| Inference blocking | When masking is configured, queries that use a masked column to filter, join, group, order, partition or deduplicate rows (`WHERE`, `HAVING`, `JOIN`, `GROUP BY`, `ORDER BY`, window specifications, `DISTINCT`, `UNION`/`INTERSECT`/`EXCEPT`, also through aliases, subqueries, CTEs and views) are rejected, because they could reveal masked values |
| Read-only connection | Demo connections use an H2 user with `SELECT` only; IBM i connections use JT400 `access=read only` |
| Audit log | One JSON line per tool call (outcome, SQL, rows, duration) to stderr or a file |
| Named queries | Curated SQL tools in YAML with typed parameters bound via `PreparedStatement` |

These controls are defence in depth. On a real IBM i, always also use a user profile that only has read
authority to the allowed libraries.

## Quick start (demo mode)

Requirements: JDK 21 or newer. The Gradle wrapper downloads Gradle itself.

```bash
git clone https://github.com/pawelwlazlo/ibmi-mcp-starter.git
cd ibmi-mcp-starter
./gradlew build          # compiles, runs tests and builds the runnable jar
./gradlew run --args=--demo
```

Or with the runnable jar:

```bash
java -jar build/libs/ibmi-mcp-starter-0.1.0-all.jar --demo
```

The tour lists libraries and tables, reads customers with masked e-mail and phone columns, runs an
aggregation and a named query, and shows write attempts, statement stacking, a non-allowlisted library
and `QCMDEXC` being rejected.

Start the MCP server on stdio (this is what MCP clients launch):

```bash
java -jar build/libs/ibmi-mcp-starter-0.1.0-all.jar
```

## Tools

| Tool | Purpose |
| --- | --- |
| `server_info` | Mode, limits, allowed libraries, masked column patterns, named queries |
| `list_schemas` | Libraries the server is allowed to read |
| `list_tables` | Tables and views in an allowed library |
| `describe_table` | Columns, types, nullability, and which columns are masked |
| `run_query` | One read-only SQL statement, with optional `max_rows` |
| `list_named_queries` | Curated named queries and their parameters |
| *named query tools* | One tool per entry in the named queries YAML, e.g. `orders_by_status`, `top_customers`, `product_stock` in demo mode |

All tools are annotated as read-only (`readOnlyHint: true`).

## Connect a real IBM i

```bash
export IBMI_MCP_MODE=ibmi
export IBMI_HOST=ibmi.example.internal
export IBMI_USER=AIREADONLY          # a profile with read-only authority
export IBMI_PASSWORD=...             # from your secret manager, never committed
export IBMI_MCP_ALLOWED_LIBRARIES=MYLIB,MYLIB2
java -jar build/libs/ibmi-mcp-starter-0.1.0-all.jar --check-config
```

See [docs/configuration.md](docs/configuration.md) for all settings and the YAML config file, and
[docs/clients.md](docs/clients.md) for Claude Desktop and Cursor configuration.

## Demo data

The demo schema is fictional: customers, products, orders and order lines of an imaginary lifting and
lashing equipment supplier. Names, e-mail addresses (`example.com`), phone numbers and identifiers are
synthetic. A second library, `HRDATA`, holds synthetic employee rows and is intentionally **not**
allowlisted, so you can see the library restriction in action.

## Development

```bash
./gradlew test           # unit tests + MCP stdio integration test
./gradlew fatJar         # build/libs/ibmi-mcp-starter-0.1.0-all.jar
```

Project layout:

```
src/main/java/dev/ibmi/mcp/
  Main.java             CLI entry point (serve, --demo, --check-config)
  McpStdioServer.java   MCP tools over stdio (official MCP Java SDK)
  QueryService.java     allowlist, limits, masking, audit
  ColumnLineage.java    lineage analysis behind fail-safe masking
  SqlGuard.java         lexical read-only SQL guard
  NamedQueries.java     YAML named queries with bound parameters
  Database.java         demo H2 database and IBM i (JT400) connections
  ServerConfig.java     environment + YAML configuration
  AuditLog.java         JSON-lines audit log
src/main/resources/demo/  synthetic schema, data and named queries
```

## Documentation

- [Configuration](docs/configuration.md)
- [Security model and production checklist](docs/security.md)
- [MCP client setup](docs/clients.md)

## License

[MIT](LICENSE)
