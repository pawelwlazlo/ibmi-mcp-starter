package dev.ibmi.mcp;

import java.util.Set;

/** Names of the built-in MCP tools; named queries may not reuse them. */
public final class ToolNames {
    public static final String LIST_SCHEMAS = "list_schemas";
    public static final String LIST_TABLES = "list_tables";
    public static final String DESCRIBE_TABLE = "describe_table";
    public static final String RUN_QUERY = "run_query";
    public static final String LIST_NAMED_QUERIES = "list_named_queries";
    public static final String SERVER_INFO = "server_info";

    public static final Set<String> BUILT_IN = Set.of(
            LIST_SCHEMAS, LIST_TABLES, DESCRIBE_TABLE, RUN_QUERY, LIST_NAMED_QUERIES, SERVER_INFO);

    private ToolNames() {}
}
