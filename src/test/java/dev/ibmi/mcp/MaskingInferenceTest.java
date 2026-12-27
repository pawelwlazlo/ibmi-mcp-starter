package dev.ibmi.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Masked columns may be returned (as {@code ***}) but must not influence which rows are returned,
 * their order or duplicate elimination, because that can reveal their values.
 */
class MaskingInferenceTest {

    @TempDir
    Path tmp;

    private Path auditFile;
    private Database db;
    private QueryService service;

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

    @ParameterizedTest
    @ValueSource(strings = {
        // WHERE
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE 'a%'",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE LOWER(EMAIL) LIKE 'a%'",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE PHONE BETWEEN '+4' AND '+5'",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE EMAIL IS NULL",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE \"EMAIL\" LIKE 'a%'",
        // aliases, derived tables, CTEs, table column lists, views
        "SELECT NAME FROM (SELECT NAME, EMAIL AS C FROM DEMOAPP.CUSTOMERS) x WHERE C LIKE 'a%'",
        "SELECT NAME FROM (SELECT NAME, EMAIL AS C FROM DEMOAPP.CUSTOMERS) AS x(NAME, C) WHERE x.C LIKE 'a%'",
        "WITH x AS (SELECT NAME, EMAIL AS C FROM DEMOAPP.CUSTOMERS) SELECT NAME FROM x WHERE C LIKE 'a%'",
        "WITH x (N, C) AS (SELECT NAME, EMAIL FROM DEMOAPP.CUSTOMERS) SELECT N FROM x WHERE C LIKE 'a%'",
        "WITH a AS (SELECT EMAIL AS E1 FROM DEMOAPP.CUSTOMERS), b AS (SELECT E1 AS E2 FROM a) SELECT E2 FROM b WHERE E2 LIKE 'a%'",
        "SELECT NAME FROM DEMOAPP.CUSTOMER_CONTACTS WHERE CONTACT LIKE 'a%'",
        "SELECT NAME FROM DEMOAPP.CUSTOMER_CONTACTS ORDER BY TEL",
        "SELECT * FROM DEMOAPP.CUSTOMERS AS c (CUSTOMER_ID, NAME, CITY, COUNTRY, CONTACT, TEL, CREDIT_LIMIT, CREATED_AT) WHERE CONTACT LIKE 'a%'",
        // view whose definition filters on a masked column
        "SELECT * FROM DEMOAPP.CUSTOMERS_WITH_PL_EMAIL",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS_WITH_PL_EMAIL ORDER BY NAME",
        // subqueries
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE CUSTOMER_ID IN (SELECT CUSTOMER_ID FROM DEMOAPP.CUSTOMERS WHERE PHONE LIKE '+48%')",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE CUSTOMER_ID IN (SELECT CUSTOMER_ID FROM DEMOAPP.CUSTOMER_CONTACTS WHERE CONTACT LIKE 'a%')",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS c WHERE EXISTS (SELECT 1 FROM DEMOAPP.CUSTOMERS c2 WHERE c2.EMAIL = c.EMAIL)",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE CUSTOMER_ID = ANY (SELECT CUSTOMER_ID FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE 'a%')",
        "SELECT z.NAME FROM (SELECT NAME, EMAIL AS C, CUSTOMER_ID FROM DEMOAPP.CUSTOMERS) z WHERE EXISTS (SELECT 1 FROM DEMOAPP.CUSTOMERS y WHERE y.CUSTOMER_ID = z.CUSTOMER_ID AND z.C LIKE 'a%')",
        "SELECT (SELECT COUNT(*) FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE 'a%') AS N FROM DEMOAPP.PRODUCTS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE CUSTOMER_ID IN (WITH q AS (SELECT CUSTOMER_ID FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE 'x%') SELECT CUSTOMER_ID FROM q)",
        "SELECT * FROM (SELECT NAME FROM DEMOAPP.CUSTOMERS ORDER BY EMAIL) x",
        // joins
        "SELECT c.NAME FROM DEMOAPP.CUSTOMERS c JOIN (SELECT CUSTOMER_ID, EMAIL AS E FROM DEMOAPP.CUSTOMERS) x ON x.E = c.EMAIL",
        "SELECT a.NAME FROM DEMOAPP.CUSTOMERS a JOIN DEMOAPP.CUSTOMER_CONTACTS b ON a.CUSTOMER_ID = b.CUSTOMER_ID AND b.CONTACT LIKE 'a%'",
        "SELECT c.NAME FROM DEMOAPP.CUSTOMERS c, DEMOAPP.CUSTOMERS d WHERE c.EMAIL = d.PHONE",
        "SELECT a.CUSTOMER_ID FROM DEMOAPP.CUSTOMERS a JOIN DEMOAPP.CUSTOMERS b USING (EMAIL)",
        "SELECT a.CUSTOMER_ID FROM DEMOAPP.CUSTOMERS a NATURAL JOIN DEMOAPP.CUSTOMERS b",
        "SELECT COUNT(*) FILTER (WHERE EMAIL LIKE 'a%') FROM DEMOAPP.CUSTOMERS",
        // grouping and HAVING
        "SELECT NAME FROM DEMOAPP.CUSTOMERS GROUP BY NAME, EMAIL",
        "SELECT NAME, EMAIL AS E FROM DEMOAPP.CUSTOMERS GROUP BY NAME, E",
        "SELECT CITY, COUNT(*) FROM DEMOAPP.CUSTOMERS GROUP BY CITY HAVING MAX(EMAIL) LIKE 'a%'",
        // ordering, aliases and ordinals
        "SELECT NAME FROM DEMOAPP.CUSTOMERS ORDER BY EMAIL",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS ORDER BY EMAIL || NAME",
        "SELECT EMAIL AS X, NAME FROM DEMOAPP.CUSTOMERS ORDER BY X",
        "SELECT EMAIL AS X, NAME FROM DEMOAPP.CUSTOMERS ORDER BY 1",
        "WITH x AS (SELECT NAME, EMAIL AS C FROM DEMOAPP.CUSTOMERS) SELECT NAME FROM x ORDER BY C",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS x ORDER BY (SELECT EMAIL FROM DEMOAPP.CUSTOMERS y WHERE y.CUSTOMER_ID = x.CUSTOMER_ID)",
        "SELECT NAME AS N FROM DEMOAPP.CUSTOMERS UNION ALL SELECT EMAIL FROM DEMOAPP.CUSTOMERS ORDER BY N",
        "SELECT NAME AS N FROM DEMOAPP.CUSTOMERS UNION ALL SELECT EMAIL FROM DEMOAPP.CUSTOMERS ORDER BY 1",
        // window functions and QUALIFY
        "SELECT NAME, ROW_NUMBER() OVER (ORDER BY EMAIL) FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME, RANK() OVER (PARTITION BY EMAIL ORDER BY NAME) FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS QUALIFY ROW_NUMBER() OVER (ORDER BY EMAIL) = 1",
        // duplicate elimination compares masked values
        "SELECT DISTINCT EMAIL FROM DEMOAPP.CUSTOMERS",
        "SELECT DISTINCT C FROM (SELECT EMAIL C FROM DEMOAPP.CUSTOMERS) x",
        "SELECT COUNT(DISTINCT EMAIL) FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS UNION SELECT EMAIL FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS EXCEPT SELECT EMAIL FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS INTERSECT SELECT EMAIL FROM DEMOAPP.CUSTOMERS"
    })
    void rejectsInferenceThroughMaskedColumns(String sql) {
        QueryService.ToolException e = assertThrows(QueryService.ToolException.class, () -> service.runQuery(sql, null), sql);
        assertTrue(e.getMessage().startsWith("Query rejected"), sql + " -> " + e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT CUSTOMER_ID, NAME, CITY, EMAIL, PHONE FROM DEMOAPP.CUSTOMERS ORDER BY CUSTOMER_ID",
        "SELECT NAME, EMAIL FROM DEMOAPP.CUSTOMERS ORDER BY NAME",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE CITY = 'Krakow' ORDER BY NAME",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE CREATED_AT >= DATE '2024-01-01' AND NAME LIKE 'W%'",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE NAME = 'EMAIL LIKE'",
        "SELECT c.NAME, COUNT(*) AS ORDERS, SUM(o.TOTAL_AMOUNT) AS REVENUE FROM DEMOAPP.ORDERS o "
                + "JOIN DEMOAPP.CUSTOMERS c ON c.CUSTOMER_ID = o.CUSTOMER_ID GROUP BY c.NAME ORDER BY REVENUE DESC",
        "SELECT * FROM DEMOAPP.ORDER_SUMMARY WHERE STATUS = 'OPEN' ORDER BY ORDER_DATE DESC",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS c WHERE EXISTS (SELECT 1 FROM DEMOAPP.ORDERS o WHERE o.CUSTOMER_ID = c.CUSTOMER_ID)",
        "SELECT a.NAME FROM DEMOAPP.CUSTOMERS a JOIN DEMOAPP.CUSTOMER_CONTACTS b USING (CUSTOMER_ID)",
        "SELECT CITY, COUNT(*) FROM DEMOAPP.CUSTOMERS GROUP BY CITY HAVING COUNT(*) >= 1",
        "SELECT COUNT(DISTINCT CITY) FROM DEMOAPP.CUSTOMERS",
        "SELECT DISTINCT CITY FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME, RANK() OVER (PARTITION BY CITY ORDER BY NAME) FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME, ROW_NUMBER() OVER (ORDER BY CUSTOMER_ID) AS RN, EMAIL FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS UNION ALL SELECT EMAIL FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS UNION SELECT CITY FROM DEMOAPP.CUSTOMERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS UNION ALL SELECT CITY FROM DEMOAPP.CUSTOMERS ORDER BY 1",
        "WITH x AS (SELECT * FROM DEMOAPP.CUSTOMERS) SELECT NAME, CITY FROM x WHERE CITY <> 'Krakow'",
        "SELECT CONTACT, TEL FROM DEMOAPP.CUSTOMER_CONTACTS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS ORDER BY NAME FETCH FIRST 3 ROWS ONLY"
    })
    void allowsQueriesThatDoNotProbeMaskedColumns(String sql) {
        Map<String, Object> r = service.runQuery(sql, null);
        assertTrue(r.containsKey("rows"), sql);
    }

    @Test
    void keepsNamedQueriesWorking() {
        assertFalse(((List<?>) service.runNamedQuery("orders_by_status", Map.of("status", "OPEN"), null).get("rows")).isEmpty());
        assertFalse(((List<?>) service.runNamedQuery("top_customers", Map.of("since", "2026-10-01", "limit", 3), null)
                .get("rows")).isEmpty());
        assertFalse(((List<?>) service.runNamedQuery("product_stock", Map.of("category", "Lifting"), null).get("rows")).isEmpty());
    }

    @Test
    void auditsRejectedInferenceAttempts() throws Exception {
        assertThrows(QueryService.ToolException.class,
                () -> service.runQuery("SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE 'a%'", null));
        String audit = Files.readString(auditFile);
        assertTrue(audit.contains("\"outcome\":\"rejected\""));
        assertTrue(audit.contains("masked column inference"));
    }

    @Test
    void doesNotRestrictQueriesWhenMaskingIsDisabled() {
        ServerConfig config = ServerConfig.load(Map.of(
                "IBMI_MCP_AUDIT_FILE", tmp.resolve("nomask.jsonl").toString(),
                "IBMI_MCP_MASK_COLUMNS", "NO_SUCH_COLUMN_PATTERN"));
        try (Database d = Database.open(config)) {
            QueryService s = new QueryService(config, d, NamedQueries.load(config), new AuditLog(config.auditFile()));
            assertFalse(((List<?>) s.runQuery("SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE '%wisla%'", null)
                    .get("rows")).isEmpty());
        }
    }
}
