package dev.ibmi.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ibmi.mcp.SqlGuard.SqlRejectedException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SqlGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM DEMOAPP.CUSTOMERS",
        "select name from demoapp.customers where city = 'Krakow'",
        "SELECT c.NAME, COUNT(*) FROM DEMOAPP.ORDERS o JOIN DEMOAPP.CUSTOMERS c ON c.CUSTOMER_ID = o.CUSTOMER_ID GROUP BY c.NAME",
        "WITH recent AS (SELECT * FROM DEMOAPP.ORDERS WHERE ORDER_DATE >= DATE '2026-11-01') SELECT COUNT(*) FROM recent",
        "WITH a AS (SELECT 1 AS X FROM SYSIBM.SYSDUMMY1), b AS (SELECT X FROM a) SELECT * FROM b",
        "SELECT * FROM DEMOAPP.ORDERS ORDER BY ORDER_DATE DESC FETCH FIRST 5 ROWS ONLY;",
        "SELECT 'DROP TABLE x; DELETE' AS TXT FROM DEMOAPP.PRODUCTS",
        "SELECT \"UPDATE\" FROM DEMOAPP.PRODUCTS",
        "SELECT CASE WHEN STATUS = 'OPEN' THEN 1 ELSE 0 END FROM DEMOAPP.ORDERS",
        "VALUES (1, 2)",
        "SELECT * FROM DEMOAPP.ORDERS UNION ALL SELECT * FROM DEMOAPP.ORDERS",
        "SELECT NAME FROM DEMOAPP.CUSTOMERS WHERE NAME LIKE '%;--%'",
    })
    void acceptsReadOnlyQueries(String sql) {
        SqlGuard.validate(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "DELETE FROM DEMOAPP.ORDERS",
        "INSERT INTO DEMOAPP.ORDERS VALUES (1)",
        "UPDATE DEMOAPP.ORDERS SET STATUS = 'X'",
        "MERGE INTO DEMOAPP.ORDERS USING x ON 1=1 WHEN MATCHED THEN DELETE",
        "DROP TABLE DEMOAPP.ORDERS",
        "CREATE TABLE X (A INT)",
        "TRUNCATE TABLE DEMOAPP.ORDERS",
        "CALL QSYS2.QCMDEXC('DSPLIBL')",
        "GRANT SELECT ON DEMOAPP.ORDERS TO PUBLIC",
        "SELECT * FROM DEMOAPP.ORDERS; DROP TABLE DEMOAPP.ORDERS",
        "SELECT * FROM DEMOAPP.ORDERS;;",
        "SELECT * FROM DEMOAPP.ORDERS -- comment",
        "SELECT * FROM DEMOAPP.ORDERS /* hidden */",
        "WITH x AS (DELETE FROM DEMOAPP.ORDERS) SELECT * FROM DEMOAPP.ORDERS",
        "SELECT * FROM FINAL TABLE (DELETE FROM DEMOAPP.ORDERS)",
        "SELECT * FROM DEMOAPP.ORDERS FOR UPDATE",
        "SELECT * INTO X FROM DEMOAPP.ORDERS",
        "SELECT QSYS2.QCMDEXC('DLTLIB X') FROM SYSIBM.SYSDUMMY1",
        "SELECT qcmdexc('x') FROM DEMOAPP.ORDERS",
        "SELECT CSVWRITE('/tmp/x.csv', 'SELECT 1') FROM DEMOAPP.ORDERS",
        "SELECT * FROM DEMOAPP.ORDERS WHERE 1 = 1 LOCK TABLE",
        "SET CURRENT SCHEMA = X",
        "",
        "   ",
        "SELECT 'unterminated FROM DEMOAPP.ORDERS",
        "SELECT (1 FROM DEMOAPP.ORDERS",
    })
    void rejectsUnsafeSql(String sql) {
        assertThrows(SqlRejectedException.class, () -> SqlGuard.validate(sql));
    }

    @Test
    void nullIsRejected() {
        assertThrows(SqlRejectedException.class, () -> SqlGuard.validate(null));
    }

    @Test
    void collectsSchemasOfTablesAndFunctionCalls() {
        var a = SqlGuard.validate("SELECT c.NAME, o.TOTAL_AMOUNT FROM DEMOAPP.ORDERS o JOIN DEMOAPP.CUSTOMERS c ON c.CUSTOMER_ID = o.CUSTOMER_ID");
        assertEquals(List.of("DEMOAPP"), a.schemas().stream().sorted().toList());

        var b = SqlGuard.validate("SELECT * FROM DEMOAPP.ORDERS, HRDATA.EMPLOYEES");
        assertTrue(b.schemas().contains("HRDATA"));
        assertTrue(b.schemas().contains("DEMOAPP"));

        var c = SqlGuard.validate("SELECT * FROM DEMOAPP.ORDERS WHERE CUSTOMER_ID IN (SELECT EMPLOYEE_ID FROM hrdata.employees)");
        assertTrue(c.schemas().contains("HRDATA"));

        var d = SqlGuard.validate("SELECT * FROM \"HRDATA\".EMPLOYEES");
        assertTrue(d.schemas().contains("HRDATA"));

        var e = SqlGuard.validate("SELECT * FROM DEMOAPP.CUSTOMERS WHERE NAME = 'FROM HRDATA.EMPLOYEES'");
        assertEquals(List.of("DEMOAPP"), List.copyOf(e.schemas()));
    }

    @Test
    void cteReferencesAreNotSchemas() {
        var a = SqlGuard.validate("WITH recent AS (SELECT * FROM DEMOAPP.ORDERS) SELECT recent.ORDER_ID FROM recent");
        assertEquals(List.of("DEMOAPP"), List.copyOf(a.schemas()));
    }

    @Test
    void stripsTrailingSemicolon() {
        assertEquals("SELECT 1 FROM SYSIBM.SYSDUMMY1", SqlGuard.validate("SELECT 1 FROM SYSIBM.SYSDUMMY1 ; ").sql());
    }
}
