package dev.ibmi.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** Append-only JSON-lines audit log. Writes to a file when configured, otherwise to stderr. */
public final class AuditLog {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private final Path file;

    public AuditLog(String file) {
        this.file = file == null ? null : Path.of(file);
    }

    public synchronized void write(String tool, String outcome, String sql, Integer rows, boolean truncated,
                                   long durationMs, String detail) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ts", Instant.now().toString());
        e.put("tool", tool);
        e.put("outcome", outcome);
        if (sql != null) {
            e.put("sql", sql.length() > 4000 ? sql.substring(0, 4000) + "..." : sql);
        }
        if (rows != null) {
            e.put("rows", rows);
        }
        e.put("truncated", truncated);
        e.put("durationMs", durationMs);
        if (detail != null) {
            e.put("detail", detail);
        }
        String line = MAPPER.writeValueAsString(e);
        if (file != null) {
            try {
                Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                return;
            } catch (IOException ex) {
                System.err.println("audit file write failed: " + ex.getMessage());
            }
        }
        System.err.println("audit " + line);
    }
}
