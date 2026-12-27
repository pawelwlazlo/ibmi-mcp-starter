package dev.ibmi.mcp;

import io.modelcontextprotocol.server.McpSyncServer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * Entry point.
 *
 * <ul>
 *   <li>no arguments: run the MCP server on stdio (for Claude Desktop, Cursor, MCP Inspector, ...);</li>
 *   <li>{@code --demo}: run a scripted tour against the configured database and print results;</li>
 *   <li>{@code --check-config}: validate configuration and named queries, then exit;</li>
 *   <li>{@code --version}, {@code --help}.</li>
 * </ul>
 */
public final class Main {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Main() {}

    public static void main(String[] args) {
        // Keep stdout clean for the MCP protocol: route java.util.logging (used by H2/JT400) to stderr.
        System.setProperty("java.util.logging.SimpleFormatter.format", "%4$s: %5$s%n");
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        for (var h : root.getHandlers()) {
            root.removeHandler(h);
        }
        var stderrHandler = new java.util.logging.ConsoleHandler();
        root.addHandler(stderrHandler);

        String command = args.length == 0 ? "serve" : args[0];
        try {
            switch (command) {
                case "serve" -> serve();
                case "--demo", "demo" -> System.exit(demo());
                case "--check-config", "check-config" -> checkConfig();
                case "--version", "-v" -> System.out.println("ibmi-mcp-starter " + QueryService.version());
                case "--help", "-h", "help" -> usage();
                default -> {
                    System.err.println("Unknown argument: " + command);
                    usage();
                    System.exit(2);
                }
            }
        } catch (ServerConfig.ConfigException e) {
            System.err.println("Configuration error: " + e.getMessage());
            System.exit(2);
        }
    }

    private static void usage() {
        System.out.println("""
                ibmi-mcp-starter - safe, read-only MCP server for IBM i / Db2 for i

                Usage:
                  ibmi-mcp-starter                 Run the MCP server on stdio
                  ibmi-mcp-starter --demo          Run a scripted tour and print results (no MCP client needed)
                  ibmi-mcp-starter --check-config  Validate configuration and named queries
                  ibmi-mcp-starter --version
                  ibmi-mcp-starter --help

                Configuration: environment variables, optionally a YAML file via IBMI_MCP_CONFIG.
                See docs/configuration.md.""");
    }

    private static void serve() {
        ServerConfig config = ServerConfig.load(System.getenv());
        Database db = Database.open(config);
        NamedQueries named = NamedQueries.load(config);
        QueryService service = new QueryService(config, db, named, new AuditLog(config.auditFile()));
        McpSyncServer server = McpStdioServer.start(service);
        System.err.println("ibmi-mcp-starter " + QueryService.version() + " ready on stdio, mode="
                + config.mode().name().toLowerCase() + ", allowed libraries=" + config.allowedLibraries());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.closeGracefully();
            db.close();
        }));
    }

    private static void checkConfig() {
        ServerConfig config = ServerConfig.load(System.getenv());
        NamedQueries named = NamedQueries.load(config);
        System.out.println("Configuration OK: mode=" + config.mode().name().toLowerCase()
                + ", allowed libraries=" + config.allowedLibraries()
                + ", maxRows=" + config.maxRows()
                + ", timeout=" + config.queryTimeoutSeconds() + "s"
                + ", named queries=" + named.all().stream().map(NamedQueries.NamedQuery::name).toList());
    }

    private record Step(String title, String tool, Map<String, Object> args, boolean expectRejected) {}

    static int demo() {
        ServerConfig config = ServerConfig.load(System.getenv());
        int failures = 0;
        try (Database db = Database.open(config)) {
            NamedQueries named = NamedQueries.load(config);
            QueryService s = new QueryService(config, db, named, new AuditLog(config.auditFile()));
            System.out.println("ibmi-mcp-starter demo, mode=" + config.mode().name().toLowerCase());
            print("server_info", s.serverInfo());

            List<Step> steps = new ArrayList<>();
            steps.add(new Step("Explore allowed libraries", ToolNames.LIST_SCHEMAS, Map.of(), false));
            if (config.mode() == ServerConfig.Mode.DEMO) {
                steps.add(new Step("List tables in DEMOAPP", ToolNames.LIST_TABLES, Map.of("schema", "DEMOAPP"), false));
                steps.add(new Step("Describe CUSTOMERS (EMAIL and PHONE are masked)", ToolNames.DESCRIBE_TABLE,
                        Map.of("schema", "DEMOAPP", "table", "CUSTOMERS"), false));
                steps.add(new Step("Read customers: sensitive columns are masked", ToolNames.RUN_QUERY,
                        Map.of("sql", "SELECT CUSTOMER_ID, NAME, CITY, EMAIL, PHONE FROM DEMOAPP.CUSTOMERS ORDER BY CUSTOMER_ID", "max_rows", 5), false));
                steps.add(new Step("Aggregate sales by customer", ToolNames.RUN_QUERY,
                        Map.of("sql", "SELECT c.NAME, COUNT(*) AS ORDERS, SUM(o.TOTAL_AMOUNT) AS REVENUE FROM DEMOAPP.ORDERS o "
                                + "JOIN DEMOAPP.CUSTOMERS c ON c.CUSTOMER_ID = o.CUSTOMER_ID GROUP BY c.NAME ORDER BY REVENUE DESC"), false));
                if (named.get("orders_by_status") != null) {
                    steps.add(new Step("Named query orders_by_status(status=OPEN)", "orders_by_status", Map.of("status", "OPEN"), false));
                }
                steps.add(new Step("Write attempt is rejected", ToolNames.RUN_QUERY,
                        Map.of("sql", "DELETE FROM DEMOAPP.ORDERS"), true));
                steps.add(new Step("Statement stacking is rejected", ToolNames.RUN_QUERY,
                        Map.of("sql", "SELECT * FROM DEMOAPP.ORDERS; DROP TABLE DEMOAPP.ORDERS"), true));
                steps.add(new Step("Library outside the allowlist is rejected", ToolNames.RUN_QUERY,
                        Map.of("sql", "SELECT * FROM HRDATA.EMPLOYEES"), true));
                steps.add(new Step("Command execution via QCMDEXC is rejected", ToolNames.RUN_QUERY,
                        Map.of("sql", "SELECT QSYS2.QCMDEXC('DSPLIBL') FROM SYSIBM.SYSDUMMY1"), true));
            } else {
                steps.add(new Step("Write attempt is rejected", ToolNames.RUN_QUERY,
                        Map.of("sql", "DELETE FROM " + config.allowedLibraries().iterator().next() + ".ANY_TABLE"), true));
            }

            for (Step step : steps) {
                System.out.println();
                System.out.println("== " + step.title());
                try {
                    Map<String, Object> result = switch (step.tool()) {
                        case ToolNames.LIST_SCHEMAS -> s.listSchemas();
                        case ToolNames.LIST_TABLES -> s.listTables((String) step.args().get("schema"));
                        case ToolNames.DESCRIBE_TABLE -> s.describeTable((String) step.args().get("schema"), (String) step.args().get("table"));
                        case ToolNames.RUN_QUERY -> s.runQuery((String) step.args().get("sql"), (Integer) step.args().get("max_rows"));
                        default -> s.runNamedQuery(step.tool(), step.args(), null);
                    };
                    if (step.args().get("sql") != null) {
                        System.out.println("SQL: " + step.args().get("sql"));
                    }
                    print(step.tool(), result);
                    if (step.expectRejected()) {
                        System.out.println("UNEXPECTED: this call should have been rejected");
                        failures++;
                    }
                } catch (QueryService.ToolException e) {
                    System.out.println("SQL: " + step.args().get("sql"));
                    System.out.println("Rejected: " + e.getMessage());
                    if (!step.expectRejected()) {
                        System.out.println("UNEXPECTED: this call should have succeeded");
                        failures++;
                    }
                }
            }
        }
        System.out.println();
        System.out.println(failures == 0 ? "Demo finished: all steps behaved as expected." : "Demo finished with " + failures + " unexpected results.");
        return failures == 0 ? 0 : 1;
    }

    private static void print(String tool, Map<String, Object> result) {
        Map<String, Object> copy = new LinkedHashMap<>(result);
        System.out.println(tool + " ->");
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(copy));
    }
}
