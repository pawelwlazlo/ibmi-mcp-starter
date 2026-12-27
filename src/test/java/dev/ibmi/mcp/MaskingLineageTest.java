package dev.ibmi.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Masking must follow column lineage through renames, subqueries, CTEs, set operations and views. */
class MaskingLineageTest {

    private static final String M = QueryService.MASK;

    @TempDir
    Path tmp;

    private Database db;
    private QueryService service;

    @BeforeEach
    void setUp() {
        ServerConfig config = ServerConfig.load(Map.of("IBMI_MCP_AUDIT_FILE", tmp.resolve("audit.jsonl").toString()));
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

    private void assertMasked(String sql, int... columns) {
        Map<String, Object> r = service.runQuery(sql, null);
        List<List<Object>> rows = rows(r);
        assertFalse(rows.isEmpty(), "no rows: " + sql);
        for (List<Object> row : rows) {
            for (int c : columns) {
                assertEquals(M, row.get(c), "column " + c + " not masked: " + sql + " -> " + r.get("rows"));
            }
        }
    }

    private void assertNotMasked(String sql, int... columns) {
        Map<String, Object> r = service.runQuery(sql, null);
        List<List<Object>> rows = rows(r);
        assertFalse(rows.isEmpty(), "no rows: " + sql);
        for (List<Object> row : rows) {
            for (int c : columns) {
                assertFalse(M.equals(row.get(c)), "column " + c + " masked unexpectedly: " + sql + " -> " + r.get("rows"));
            }
        }
    }

    @Test
    void masksRenamedColumnsFromDerivedTables() {
        assertMasked("SELECT CONTACT FROM (SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT x.CONTACT FROM (SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT * FROM (SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT CONTACT FROM (SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS) AS x(CONTACT)", 0);
        assertMasked("SELECT C FROM (SELECT EMAIL C FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT \"C\" FROM (SELECT EMAIL AS \"C\" FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT * FROM (SELECT * FROM (SELECT PHONE P1 FROM DEMOAPP.CUSTOMERS) a) b", 0);
        assertMasked("SELECT * FROM (SELECT EMAIL AS NAME FROM DEMOAPP.CUSTOMERS) x", 0);
    }

    @Test
    void masksRenamedColumnsFromCommonTableExpressions() {
        assertMasked("WITH x AS (SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS) SELECT CONTACT FROM x", 0);
        assertMasked("WITH x (CONTACT) AS (SELECT EMAIL FROM DEMOAPP.CUSTOMERS) SELECT CONTACT FROM x", 0);
        assertMasked("WITH a AS (SELECT EMAIL AS E1 FROM DEMOAPP.CUSTOMERS), b AS (SELECT E1 AS E2 FROM a) SELECT E2 FROM b", 0);
        assertMasked("SELECT C AS D FROM (WITH q AS (SELECT PHONE AS C FROM DEMOAPP.CUSTOMERS) SELECT C FROM q) x", 0);
    }

    @Test
    void masksExpressionsOverRenamedColumns() {
        assertMasked("SELECT MAX(E) FROM (SELECT EMAIL E FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT LISTAGG(C, ',') FROM (SELECT EMAIL C FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT CASE WHEN 1 = 1 THEN C ELSE 'x' END FROM (SELECT EMAIL C FROM DEMOAPP.CUSTOMERS) x", 0);
        // SELECT DISTINCT on a masked column is rejected (see MaskingInferenceTest).
        assertMasked("SELECT C FROM (SELECT EMAIL C FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT NAME || C AS X FROM (SELECT NAME, EMAIL C FROM DEMOAPP.CUSTOMERS) x", 0);
        assertMasked("SELECT (SELECT C FROM (SELECT EMAIL C FROM DEMOAPP.CUSTOMERS) y FETCH FIRST 1 ROW ONLY) AS Z FROM DEMOAPP.PRODUCTS", 0);
        assertMasked("SELECT ROW_NUMBER() OVER (ORDER BY CUSTOMER_ID) AS RN, C FROM (SELECT CUSTOMER_ID, EMAIL C FROM DEMOAPP.CUSTOMERS) x", 1);
    }

    @Test
    void masksSetOperationsByPosition() {
        assertMasked("SELECT NAME AS N FROM DEMOAPP.CUSTOMERS WHERE 1 = 0 UNION ALL SELECT EMAIL FROM DEMOAPP.CUSTOMERS", 0);
        assertMasked("SELECT C FROM (SELECT EMAIL AS C FROM DEMOAPP.CUSTOMERS UNION ALL SELECT NAME FROM DEMOAPP.CUSTOMERS) x", 0);
        // UNION without ALL compares masked values and is rejected (see MaskingInferenceTest).
        assertMasked("SELECT NAME FROM DEMOAPP.CUSTOMERS UNION ALL SELECT EMAIL FROM DEMOAPP.CUSTOMERS", 0);
    }

    @Test
    void masksRenamedColumnsOfViewsAndTableColumnLists() {
        assertMasked("SELECT CONTACT, TEL FROM DEMOAPP.CUSTOMER_CONTACTS", 0, 1);
        assertMasked("SELECT * FROM DEMOAPP.CUSTOMER_CONTACTS", 2, 3);
        assertMasked("SELECT CONTACT AS X FROM DEMOAPP.CUSTOMER_CONTACTS", 0);
        assertMasked("SELECT * FROM (SELECT * FROM DEMOAPP.CUSTOMER_CONTACTS) v", 2, 3);
        assertMasked("SELECT CONTACT FROM DEMOAPP.CUSTOMERS AS c (CUSTOMER_ID, NAME, CITY, COUNTRY, CONTACT, TEL, CREDIT_LIMIT, CREATED_AT)", 0);
        assertMasked("SELECT c.* FROM DEMOAPP.CUSTOMERS AS c (CUSTOMER_ID, NAME, CITY, COUNTRY, CONTACT, TEL, CREDIT_LIMIT, CREATED_AT)", 4, 5);
        assertNotMasked("SELECT NAME FROM DEMOAPP.CUSTOMER_CONTACTS", 0);
    }

    @Test
    void keepsOrdinaryQueriesVisible() {
        assertNotMasked("SELECT c.NAME, COUNT(*) AS ORDERS, SUM(o.TOTAL_AMOUNT) AS REVENUE FROM DEMOAPP.ORDERS o "
                + "JOIN DEMOAPP.CUSTOMERS c ON c.CUSTOMER_ID = o.CUSTOMER_ID GROUP BY c.NAME", 0, 1, 2);
        assertNotMasked("SELECT * FROM DEMOAPP.ORDER_SUMMARY", 0, 1, 2, 3, 4, 5);
        assertNotMasked("SELECT * FROM DEMOAPP.ORDER_SUMMARY AS s (A, B, C, D, E, F)", 0, 1, 2, 3, 4, 5);
        assertNotMasked("SELECT o.ORDER_ID, s.CUSTOMER_NAME FROM DEMOAPP.ORDERS o JOIN DEMOAPP.ORDER_SUMMARY s ON s.ORDER_ID = o.ORDER_ID", 0, 1);
        assertNotMasked("SELECT CAST(CUSTOMER_ID AS VARCHAR(10)) AS ID, SUBSTR(NAME, 1, 3) FROM DEMOAPP.CUSTOMERS", 0, 1);
        assertNotMasked("SELECT COUNT(*) FROM DEMOAPP.CUSTOMERS", 0);
        // Predicates and join conditions on masked columns are rejected (see MaskingInferenceTest).
        assertNotMasked("SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE EXISTS (SELECT 1 FROM DEMOAPP.CUSTOMERS c2 WHERE c2.CITY = DEMOAPP.CUSTOMERS.CITY)", 0);
        assertNotMasked("SELECT c.NAME FROM DEMOAPP.CUSTOMERS c JOIN (SELECT CUSTOMER_ID, CITY AS E FROM DEMOAPP.CUSTOMERS) x ON x.E = c.CITY", 0);
        assertNotMasked("SELECT NAME FROM DEMOAPP.CUSTOMERS UNION SELECT CITY FROM DEMOAPP.CUSTOMERS", 0);
        assertNotMasked("SELECT CUSTOMERS.NAME, ORDERS.TOTAL_AMOUNT FROM DEMOAPP.CUSTOMERS JOIN DEMOAPP.ORDERS ON ORDERS.CUSTOMER_ID = CUSTOMERS.CUSTOMER_ID", 0, 1);
        assertNotMasked("WITH x AS (SELECT * FROM DEMOAPP.CUSTOMERS) SELECT NAME, CITY FROM x", 0, 1);

        Map<String, Object> all = service.runQuery("SELECT * FROM DEMOAPP.CUSTOMERS", null);
        assertEquals(List.of("EMAIL", "PHONE"), all.get("maskedColumns"));
        assertTrue(rows(all).get(0).get(1) instanceof String);

        Map<String, Object> named = service.runNamedQuery("top_customers", Map.of("since", "2026-10-01", "limit", 3), null);
        for (List<Object> row : rows(named)) {
            for (Object v : row) {
                assertFalse(M.equals(v), "named query masked unexpectedly: " + named.get("rows"));
            }
        }
        Map<String, Object> stock = service.runNamedQuery("product_stock", Map.of("category", "Lifting"), null);
        assertFalse(stock.containsKey("maskedColumns"));
    }

    @Test
    void masksDirectSensitiveColumnsAsBefore() {
        assertMasked("SELECT EMAIL AS CONTACT FROM DEMOAPP.CUSTOMERS", 0);
        assertMasked("SELECT EMAIL CONTACT FROM DEMOAPP.CUSTOMERS", 0);
        assertMasked("SELECT LOWER(EMAIL) FROM DEMOAPP.CUSTOMERS", 0);
        assertMasked("SELECT \"EMAIL\" FROM DEMOAPP.CUSTOMERS", 0);
        assertMasked("SELECT NAME, (SELECT MAX(EMAIL) FROM DEMOAPP.CUSTOMERS) FROM DEMOAPP.CUSTOMERS", 1);
        assertNotMasked("SELECT NAME, (SELECT MAX(EMAIL) FROM DEMOAPP.CUSTOMERS) FROM DEMOAPP.CUSTOMERS", 0);
    }
}
