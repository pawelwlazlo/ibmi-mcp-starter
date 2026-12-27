package dev.ibmi.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/** Opens read-only JDBC connections to the synthetic demo database or to a real IBM i (JT400). */
public final class Database implements AutoCloseable {

    private final ServerConfig config;
    private final String demoUrl;
    /** Keeps the in-memory demo database alive between query connections. */
    private Connection demoKeeper;

    private Database(ServerConfig config, String demoUrl) {
        this.config = config;
        this.demoUrl = demoUrl;
    }

    public static Database open(ServerConfig config) {
        if (config.mode() == ServerConfig.Mode.DEMO) {
            String url = "jdbc:h2:mem:ibmi_demo_" + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=DB2;DATABASE_TO_UPPER=TRUE";
            Database db = new Database(config, url);
            db.loadDemoData();
            return db;
        }
        try {
            Class.forName("com.ibm.as400.access.AS400JDBCDriver");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JT400 driver not found on the classpath");
        }
        return new Database(config, null);
    }

    public ServerConfig.Mode mode() {
        return config.mode();
    }

    /** A new connection that is read-only at the JDBC level. Caller closes it. */
    public Connection connect() throws SQLException {
        Connection c;
        if (demoUrl != null) {
            c = DriverManager.getConnection(demoUrl, DEMO_READER, "");
        } else {
            ServerConfig.Ibmi ibmi = config.ibmi();
            Properties p = new Properties();
            p.setProperty("user", ibmi.user());
            p.setProperty("password", ibmi.password());
            p.setProperty("access", "read only");
            p.setProperty("naming", "sql");
            p.setProperty("prompt", "false");
            p.setProperty("errors", "full");
            p.setProperty("block size", "512");
            if (ibmi.defaultLibrary() != null && !ibmi.defaultLibrary().isBlank()) {
                p.setProperty("libraries", ibmi.defaultLibrary().trim());
            }
            ibmi.extraProperties().forEach(p::setProperty);
            c = DriverManager.getConnection("jdbc:as400://" + ibmi.host().trim(), p);
        }
        c.setReadOnly(true);
        c.setAutoCommit(true);
        return c;
    }

    private void loadDemoData() {
        String script = readResource("/demo/demo-data.sql");
        try (Connection c = DriverManager.getConnection(demoUrl, "sa", ""); Statement st = c.createStatement()) {
            for (String stmt : splitStatements(script)) {
                st.execute(stmt);
            }
            // Query connections use a user that may only SELECT, so the demo database is read-only
            // at the database level as well (H2 ignores Connection.setReadOnly).
            st.execute("CREATE USER " + DEMO_READER + " PASSWORD ''");
            st.execute("GRANT SELECT ON SCHEMA DEMOAPP TO " + DEMO_READER);
            st.execute("GRANT SELECT ON SCHEMA HRDATA TO " + DEMO_READER);
            demoKeeper = DriverManager.getConnection(demoUrl, "sa", "");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot load demo data: " + e.getMessage(), e);
        }
    }

    private static final String DEMO_READER = "DEMO_READER";

    static String readResource(String path) {
        try (InputStream in = Database.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read resource " + path, e);
        }
    }

    /** Splits a SQL script on semicolons outside string literals; ignores {@code --} comment lines. */
    static List<String> splitStatements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        for (String line : script.split("\\R")) {
            if (!inString && line.strip().startsWith("--")) {
                continue;
            }
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                if (ch == '\'') {
                    inString = !inString;
                }
                if (ch == ';' && !inString) {
                    if (!cur.toString().isBlank()) {
                        out.add(cur.toString().strip());
                    }
                    cur.setLength(0);
                } else {
                    cur.append(ch);
                }
            }
            cur.append('\n');
        }
        if (!cur.toString().isBlank()) {
            out.add(cur.toString().strip());
        }
        return out;
    }

    @Override
    public void close() {
        if (demoUrl != null) {
            if (demoKeeper != null) {
                try {
                    demoKeeper.close();
                } catch (SQLException ignored) {
                    // shutting down anyway
                }
            }
            try (Connection c = DriverManager.getConnection(demoUrl, "sa", ""); Statement st = c.createStatement()) {
                st.execute("SHUTDOWN");
            } catch (SQLException ignored) {
                // in-memory database disappears with the JVM anyway
            }
        }
    }
}
