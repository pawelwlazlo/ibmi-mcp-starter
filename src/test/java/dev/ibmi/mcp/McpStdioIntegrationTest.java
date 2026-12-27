package dev.ibmi.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** End-to-end test: starts the real server process and talks MCP JSON-RPC over stdio. */
class McpStdioIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path tmp;

    @Test
    void speaksMcpOverStdio() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(java, "-cp", classpath, "dev.ibmi.mcp.Main");
        pb.environment().put("IBMI_MCP_AUDIT_FILE", tmp.resolve("audit.jsonl").toString());
        pb.environment().remove("IBMI_MCP_MODE");
        pb.redirectError(new File(tmp.resolve("stderr.txt").toFile().getAbsolutePath()));
        Process p = pb.start();
        List<String> stdoutLines = new ArrayList<>();
        try (BufferedWriter in = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");
            JsonNode init = read(out, stdoutLines);
            assertEquals("ibmi-mcp-starter", init.path("result").path("serverInfo").path("name").asString());

            send(in, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            JsonNode tools = read(out, stdoutLines).path("result").path("tools");
            List<String> names = new ArrayList<>();
            tools.forEach(t -> names.add(t.path("name").asString()));
            assertTrue(names.containsAll(List.of("server_info", "list_schemas", "list_tables", "describe_table",
                    "run_query", "list_named_queries", "orders_by_status", "top_customers", "product_stock")), names.toString());

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"run_query\",\"arguments\":{\"sql\":\"SELECT NAME, EMAIL FROM DEMOAPP.CUSTOMERS ORDER BY CUSTOMER_ID\",\"max_rows\":2}}}");
            JsonNode q = read(out, stdoutLines).path("result");
            assertFalse(q.path("isError").asBoolean(false), q.toString());
            JsonNode sc = q.path("structuredContent");
            assertEquals(2, sc.path("rowCount").asInt());
            assertEquals("***", sc.path("rows").get(0).get(1).asString());

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"run_query\",\"arguments\":{\"sql\":\"DROP TABLE DEMOAPP.CUSTOMERS\"}}}");
            JsonNode bad = read(out, stdoutLines).path("result");
            assertTrue(bad.path("isError").asBoolean(false), bad.toString());

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"orders_by_status\",\"arguments\":{\"status\":\"OPEN\"}}}");
            JsonNode named = read(out, stdoutLines).path("result");
            assertFalse(named.path("isError").asBoolean(false), named.toString());
            assertEquals(3, named.path("structuredContent").path("rowCount").asInt());

            send(in, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"list_tables\",\"arguments\":{\"schema\":\"HRDATA\"}}}");
            JsonNode hr = read(out, stdoutLines).path("result");
            assertTrue(hr.path("isError").asBoolean(false), hr.toString());
        } finally {
            p.destroy();
            assertTrue(p.waitFor(10, TimeUnit.SECONDS) || !p.isAlive());
        }
        for (String line : stdoutLines) {
            assertTrue(line.startsWith("{"), "stdout must carry only JSON-RPC messages, got: " + line);
        }
    }

    private static void send(BufferedWriter in, String json) throws Exception {
        in.write(json);
        in.newLine();
        in.flush();
    }

    private static JsonNode read(BufferedReader out, List<String> lines) throws Exception {
        String line = out.readLine();
        if (line == null) {
            throw new AssertionError("Server closed stdout before responding");
        }
        lines.add(line);
        return JSON.readTree(line);
    }

    @Test
    void configRequiresCredentialsInIbmiMode() {
        var e = org.junit.jupiter.api.Assertions.assertThrows(ServerConfig.ConfigException.class,
                () -> ServerConfig.load(Map.of("IBMI_MCP_MODE", "ibmi")));
        assertTrue(e.getMessage().contains("ALLOWED_LIBRARIES") || e.getMessage().contains("IBMI_HOST"));
        ServerConfig c = ServerConfig.load(Map.of(
                "IBMI_MCP_MODE", "ibmi",
                "IBMI_MCP_ALLOWED_LIBRARIES", "mylib, otherlib",
                "IBMI_HOST", "ibmi.example.internal",
                "IBMI_USER", "readonly",
                "IBMI_PASSWORD", "secret-value"));
        assertEquals(java.util.Set.of("MYLIB", "OTHERLIB"), c.allowedLibraries());
        assertFalse(c.ibmi().toString().contains("secret-value"));
    }
}
