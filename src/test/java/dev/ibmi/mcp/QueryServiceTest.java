package dev.ibmi.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ibmi.mcp.QueryService.ToolException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QueryServiceTest {

    @TempDir
    Path tmp;

    private Database db;
    private QueryService service;
    private Path auditFile;

    @BeforeEach
    void setUp() {
        auditFile = tmp.resolve("audit.jsonl");
        ServerConfig config = ServerConfig.load(Map.of("IBMI_MCP_AUDIT_FILE", auditFile.toString()));
        db = Database.open(config);
        service = new QueryService(config, db, NamedQueries.load(config), new AuditLog(config.auditFile()));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> rows(Map<String, Object> r) {
        return (List<List<Object>>) r.get("rows");
    }

    @Test
    void defaultsAreDemoAndReadOnly() {
        ServerConfig c = ServerConfig.load(Map.of());
        assertEquals(ServerConfig.Mode.DEMO, c.mode());
        assertEquals(java.util.Set.of("DEMOAPP"), c.allowedLibraries());
        assertFalse(c.allowUnqualified());
    }

    @Test
    void listsOnlyAllowedSchemas() {
        @SuppressWarnings("unchecked")
        List<String> schemas = (List<String>) service.listSchemas().get("schemas");
        assertTrue(schemas.contains("DEMOAPP"));
        assertFalse(schemas.contains("HRDATA"));
    }

    @Test
    void listsTablesAndDescribesColumns() {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) service.listTables("demoapp").get("tables");
        List<String> names = tables.stream().map(t -> (String) t.get("name")).toList();
        assertTrue(names.containsAll(List.of("CUSTOMERS", "ORDERS", "ORDER_LINES", "PRODUCTS", "ORDER_SUMMARY")), names.toString());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cols = (List<Map<String, Object>>) service.describeTable("DEMOAPP", "CUSTOMERS").get("columns");
        Map<String, Object> email = cols.stream().filter(c -> "EMAIL".equals(c.get("name"))).findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, email.get("masked"));

        assertThrows(ToolException.class, () -> service.listTables("HRDATA"));
        assertThrows(ToolException.class, () -> service.describeTable("HRDATA", "EMPLOYEES"));
    }

    @Test
    void masksSensitiveColumns() {
        Map<String, Object> r = service.runQuery("SELECT CUSTOMER_ID, NAME, EMAIL, PHONE FROM DEMOAPP.CUSTOMERS ORDER BY CUSTOMER_ID", null);
        List<List<Object>> rows = rows(r);
        assertEquals(8, rows.size());
        assertEquals("Wisla Logistics Sp. z o.o.", rows.get(0).get(1));
        assertEquals(QueryService.MASK, rows.get(0).get(2));
        assertEquals(QueryService.MASK, rows.get(0).get(3));
        assertEquals(List.of("EMAIL", "PHONE"), r.get("maskedColumns"));
    }

    @Test
    void masksAliasedSensitiveColumnsBySourceName() {
        Map<String, Object> r = service.runQuery("SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS", 1);
        assertEquals(QueryService.MASK, rows(r).get(0).get(0));
    }

    @Test
    void enforcesRowLimit() {
        Map<String, Object> r = service.runQuery("SELECT * FROM DEMOAPP.ORDER_LINES", 3);
        assertEquals(3, rows(r).size());
        assertEquals(Boolean.TRUE, r.get("truncated"));

        Map<String, Object> capped = service.runQuery("SELECT * FROM DEMOAPP.ORDER_LINES", 100_000);
        assertEquals(22, rows(capped).size());
    }

    @Test
    void rejectsWritesStackingCommentsAndOtherLibraries() throws Exception {
        for (String sql : List.of(
                "DELETE FROM DEMOAPP.ORDERS",
                "SELECT * FROM DEMOAPP.ORDERS; DELETE FROM DEMOAPP.ORDERS",
                "SELECT * FROM DEMOAPP.ORDERS -- x",
                "SELECT * FROM HRDATA.EMPLOYEES",
                "SELECT * FROM DEMOAPP.ORDERS, HRDATA.EMPLOYEES",
                "SELECT * FROM ORDERS",
                "SELECT QSYS2.QCMDEXC('DSPLIBL') FROM SYSIBM.SYSDUMMY1",
                "SELECT * FROM QSYS2.SYSTABLES")) {
            assertThrows(ToolException.class, () -> service.runQuery(sql, null), sql);
        }
        // Data is intact after the rejected writes.
        assertEquals(16, rows(service.runQuery("SELECT ORDER_ID FROM DEMOAPP.ORDERS", null)).size());

        String audit = Files.readString(auditFile);
        assertTrue(audit.contains("\"outcome\":\"rejected\""));
    }

    @Test
    void databaseConnectionIsReadOnly() throws Exception {
        try (var c = db.connect(); var st = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> st.execute("DELETE FROM DEMOAPP.ORDERS"));
        }
    }

    @Test
    void runsNamedQueriesWithBoundParameters() {
        Map<String, Object> r = service.runNamedQuery("orders_by_status", Map.of("status", "OPEN"), null);
        assertEquals(3, rows(r).size());

        Map<String, Object> top = service.runNamedQuery("top_customers", Map.of("since", "2026-11-01", "limit", 2), null);
        assertEquals(2, rows(top).size());

        // Injection attempt is treated as a literal value.
        Map<String, Object> inj = service.runNamedQuery("orders_by_status", Map.of("status", "OPEN' OR '1'='1"), null);
        assertEquals(0, rows(inj).size());

        assertThrows(ToolException.class, () -> service.runNamedQuery("orders_by_status", Map.of(), null));
        assertThrows(ToolException.class, () -> service.runNamedQuery("top_customers", Map.of("since", "yesterday", "limit", 2), null));
        assertThrows(ToolException.class, () -> service.runNamedQuery("does_not_exist", Map.of(), null));
    }

    @Test
    void demoTourBehavesAsExpected() {
        assertEquals(0, Main.demo());
    }
}
