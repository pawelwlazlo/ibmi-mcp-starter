package dev.ibmi.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.json.JsonMapper;

/** Wires {@link QueryService} operations to MCP tools over the stdio transport. */
public final class McpStdioServer {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private McpStdioServer() {}

    public static McpSyncServer start(QueryService service) {
        var transport = new StdioServerTransportProvider(McpJsonDefaults.getMapper());
        var spec = McpServer.sync(transport)
                .serverInfo("ibmi-mcp-starter", QueryService.version())
                .instructions("Read-only access to IBM i / Db2 for i. Every table must be qualified with its library "
                        + "(for example DEMOAPP.CUSTOMERS). Only SELECT queries are accepted; results are row-limited "
                        + "and sensitive columns are masked. Use list_schemas, list_tables and describe_table to explore.")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build());
        for (var tool : tools(service)) {
            spec.toolCall(tool.tool(), tool.callHandler());
        }
        return spec.build();
    }

    static List<McpServerFeatures.SyncToolSpecification> tools(QueryService service) {
        List<McpServerFeatures.SyncToolSpecification> tools = new ArrayList<>();
        McpSchema.ToolAnnotations ro = McpSchema.ToolAnnotations.builder()
                .readOnlyHint(true).destructiveHint(false).idempotentHint(true).openWorldHint(false).build();

        tools.add(tool(ToolNames.SERVER_INFO, "Server info",
                "Shows the server mode, safety limits, allowed libraries and masked column patterns.",
                schema(Map.of(), List.of()), ro,
                args -> service.serverInfo()));

        tools.add(tool(ToolNames.LIST_SCHEMAS, "List libraries",
                "Lists libraries (schemas) that this server is allowed to read.",
                schema(Map.of(), List.of()), ro,
                args -> service.listSchemas()));

        tools.add(tool(ToolNames.LIST_TABLES, "List tables",
                "Lists tables and views in an allowed library.",
                schema(Map.of("schema", prop("string", "Library (schema) name, e.g. DEMOAPP")), List.of("schema")), ro,
                args -> service.listTables(str(args, "schema"))));

        tools.add(tool(ToolNames.DESCRIBE_TABLE, "Describe table",
                "Lists columns of a table or view, with types and which columns are masked.",
                schema(Map.of(
                        "schema", prop("string", "Library (schema) name, e.g. DEMOAPP"),
                        "table", prop("string", "Table or view name, e.g. CUSTOMERS")), List.of("schema", "table")), ro,
                args -> service.describeTable(str(args, "schema"), str(args, "table"))));

        tools.add(tool(ToolNames.RUN_QUERY, "Run read-only query",
                "Runs a single read-only SELECT (or WITH ... SELECT) statement. Tables must be qualified with an "
                        + "allowed library. Writes, DDL, multiple statements, comments and command functions are rejected.",
                schema(Map.of(
                        "sql", prop("string", "The SELECT statement to run"),
                        "max_rows", prop("integer", "Optional row limit, capped by the server maximum")), List.of("sql")), ro,
                args -> service.runQuery(str(args, "sql"), integer(args, "max_rows"))));

        tools.add(tool(ToolNames.LIST_NAMED_QUERIES, "List named queries",
                "Lists curated named queries, each exposed as its own tool with typed parameters.",
                schema(Map.of(), List.of()), ro,
                args -> {
                    List<Map<String, Object>> list = new ArrayList<>();
                    for (var q : service.namedQueries().all()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("name", q.name());
                        m.put("description", q.description());
                        m.put("parameters", q.params());
                        list.add(m);
                    }
                    return Map.of("namedQueries", list);
                }));

        for (var q : service.namedQueries().all()) {
            Map<String, Object> props = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();
            for (var p : q.params()) {
                String type = switch (p.type()) {
                    case STRING, DATE -> "string";
                    case INTEGER -> "integer";
                    case DECIMAL -> "number";
                };
                String desc = p.description() + (p.type() == NamedQueries.ParamType.DATE ? " (YYYY-MM-DD)" : "");
                props.put(p.name(), prop(type, desc.strip()));
                if (p.required() && q.paramOrder().contains(p.name())) {
                    required.add(p.name());
                }
            }
            props.put("max_rows", prop("integer", "Optional row limit, capped by the server maximum"));
            tools.add(tool(q.name(), q.name(), q.description(), schema(props, required), ro,
                    args -> service.runNamedQuery(q.name(), args, integer(args, "max_rows"))));
        }
        return tools;
    }

    private static McpServerFeatures.SyncToolSpecification tool(String name, String title, String description,
            Map<String, Object> inputSchema, McpSchema.ToolAnnotations annotations,
            Function<Map<String, Object>, Map<String, Object>> handler) {
        McpSchema.Tool t = McpSchema.Tool.builder(name, inputSchema)
                .title(title)
                .description(description)
                .annotations(annotations)
                .build();
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(t)
                .callHandler((exchange, request) -> {
                    try {
                        Map<String, Object> result = handler.apply(request.arguments() == null ? Map.of() : request.arguments());
                        return McpSchema.CallToolResult.builder()
                                .addTextContent(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result))
                                .structuredContent(result)
                                .isError(false)
                                .build();
                    } catch (QueryService.ToolException e) {
                        return error(e.getMessage());
                    } catch (RuntimeException e) {
                        System.err.println("tool " + name + " failed: " + e);
                        return error("Internal error while executing " + name);
                    }
                })
                .build();
    }

    private static McpSchema.CallToolResult error(String message) {
        return McpSchema.CallToolResult.builder()
                .addTextContent("Rejected: " + message)
                .structuredContent(Map.of("error", message))
                .isError(true)
                .build();
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (!required.isEmpty()) {
            s.put("required", required);
        }
        s.put("additionalProperties", false);
        return s;
    }

    private static Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    private static String str(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static Integer integer(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new QueryService.ToolException("Parameter '" + key + "' must be an integer");
        }
    }
}
