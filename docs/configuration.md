# Configuration

Configuration comes from environment variables, optionally from a YAML file referenced by
`IBMI_MCP_CONFIG`. Environment variables win over the YAML file, which wins over the defaults.

## Settings

| Environment variable | YAML key | Default | Description |
| --- | --- | --- | --- |
| `IBMI_MCP_MODE` | `mode` | `demo` | `demo` (embedded synthetic database) or `ibmi` (real IBM i via JT400) |
| `IBMI_MCP_ALLOWED_LIBRARIES` | `allowedLibraries` | `DEMOAPP` in demo mode; required in `ibmi` mode | Comma-separated libraries the server may read |
| `IBMI_MCP_BLOCKED_LIBRARIES` | `blockedLibraries` | none | Extra libraries to block, in addition to system schemas |
| `IBMI_MCP_ALLOW_UNQUALIFIED` | `allowUnqualified` | `false` | Allow queries whose tables are not qualified with a library |
| `IBMI_MCP_MAX_ROWS` | `maxRows` | `100` | Maximum rows returned per query (1-10000) |
| `IBMI_MCP_QUERY_TIMEOUT_SECONDS` | `queryTimeoutSeconds` | `15` | JDBC query timeout (1-600) |
| `IBMI_MCP_MASK_COLUMNS` | `maskColumns` | `*PASSWORD*`, `*PASSWD*`, `*SECRET*`, `*TOKEN*`, `*PESEL*`, `*SSN*`, `*NATIONAL_ID*`, `*CREDIT_CARD*`, `*CARD_NUMBER*`, `*IBAN*`, `*SALARY*`, `*EMAIL*`, `*PHONE*` | Column name globs (`*`, `?`) whose values are replaced with `***`. Masked columns may be returned (as `***`) but queries that use them in filters, joins, grouping, ordering, window specifications or duplicate elimination are rejected |
| `IBMI_MCP_AUDIT_FILE` | `auditFile` | stderr | Append-only JSON-lines audit file |
| `IBMI_MCP_NAMED_QUERIES` | `namedQueries` | bundled demo queries in demo mode | YAML file with named queries |
| `IBMI_HOST` | `ibmi.host` | none | IBM i host name or IP (required in `ibmi` mode) |
| `IBMI_USER` | none | none | IBM i user profile (required in `ibmi` mode, environment only) |
| `IBMI_PASSWORD` | none | none | IBM i password (required in `ibmi` mode, environment only) |
| `IBMI_DEFAULT_LIBRARY` | `ibmi.defaultLibrary` | none | Library list for the JT400 `libraries` property |

Credentials are read only from environment variables so they never end up in a committed file.
Load them from your secret manager (for example the 1Password CLI: `op run -- ...`) when starting the client or server.

System schemas blocked by default: `QSYS`, `QSYS2`, `SYSIBM`, `SYSIBMADM`, `SYSPROC`, `SYSTOOLS`,
`SYSFUN`, `SYSCAT`, `SYSSTAT`, `INFORMATION_SCHEMA`, `QGPL`, `QTEMP`, `QUSRSYS`, `QRECOVERY`, `QSPL`.
A blocked library stays blocked even if it is listed in the allowlist.

## YAML example

```yaml
mode: ibmi
allowedLibraries: [MYLIB, MYLIB2]
maxRows: 200
queryTimeoutSeconds: 20
maskColumns: ["*EMAIL*", "*PHONE*", "*SALARY*", "CUST_TAX_ID"]
auditFile: /var/log/ibmi-mcp/audit.jsonl
namedQueries: named-queries.yaml
ibmi:
  host: ibmi.example.internal
  defaultLibrary: MYLIB
  properties:
    secure: "true"        # TLS to the IBM i host servers
```

Relative paths in the YAML file are resolved against the directory of that file.

## IBM i connection

In `ibmi` mode the server connects with:

```
jdbc:as400://<IBMI_HOST>
  user=<IBMI_USER> password=<IBMI_PASSWORD>
  access=read only      # JT400 rejects INSERT/UPDATE/DELETE on this connection
  naming=sql            # LIBRARY.TABLE notation
  prompt=false
```

Extra JT400 properties can be added under `ibmi.properties`.

## Named queries

```yaml
queries:
  - name: orders_by_status
    description: Orders with the given status, newest first.
    sql: |
      SELECT ORDER_ID, CUSTOMER_NAME, ORDER_DATE, STATUS, TOTAL_AMOUNT
      FROM DEMOAPP.ORDER_SUMMARY
      WHERE STATUS = :status
      ORDER BY ORDER_DATE DESC
    parameters:
      - name: status
        type: string        # string | integer | decimal | date (YYYY-MM-DD)
        description: OPEN, SHIPPED, INVOICED or CANCELLED
        required: true
```

Each named query becomes its own MCP tool. At startup every named query passes through the same SQL
guard and library allowlist as ad-hoc queries; an invalid definition stops the server with a clear error.
Parameters are bound with `PreparedStatement`, never concatenated.
