# MCP client setup

Build the runnable jar first:

```bash
./gradlew fatJar
```

Use absolute paths in client configuration.

## Claude Desktop

`claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "ibmi-demo": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/ibmi-mcp-starter/build/libs/ibmi-mcp-starter-0.1.0-all.jar"]
    }
  }
}
```

Real IBM i (credentials injected from the environment that starts Claude Desktop, or via a wrapper script
that loads them from a secret manager):

```json
{
  "mcpServers": {
    "ibmi": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/ibmi-mcp-starter-0.1.0-all.jar"],
      "env": {
        "IBMI_MCP_MODE": "ibmi",
        "IBMI_HOST": "ibmi.example.internal",
        "IBMI_MCP_ALLOWED_LIBRARIES": "MYLIB",
        "IBMI_MCP_AUDIT_FILE": "/absolute/path/to/audit.jsonl"
      }
    }
  }
}
```

Do not put `IBMI_PASSWORD` into a config file that is synced or committed; load it from a secret manager.

## Cursor

`.cursor/mcp.json` uses the same `mcpServers` structure as above.

## MCP Inspector

```bash
npx @modelcontextprotocol/inspector java -jar build/libs/ibmi-mcp-starter-0.1.0-all.jar
```

## Manual stdio session

```bash
printf '%s\n' \
  '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"cli","version":"1"}}}' \
  '{"jsonrpc":"2.0","method":"notifications/initialized"}' \
  '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' \
  | java -jar build/libs/ibmi-mcp-starter-0.1.0-all.jar
```

The server writes only JSON-RPC messages to stdout; logs and audit entries go to stderr unless
`IBMI_MCP_AUDIT_FILE` is set.
