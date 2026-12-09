package com.sidpatchy.sparrow.server;

import java.sql.SQLException;
import java.util.Map;

/** Persisted scan policy; environment variables supply initial defaults. */
record ScanSettings(boolean scanOnStart, boolean onlineMetadata, int workers) {
    static ScanSettings get(Database db) throws SQLException {
        return db.read(c -> {
            var values = Database.rows(c, "SELECT name,value FROM server_setting WHERE name IN ('scan.onStart','scan.onlineMetadata','scan.workers')");
            boolean startup = Boolean.parseBoolean(System.getenv("SPARROW_SCAN_ON_START"));
            boolean online = !Boolean.parseBoolean(System.getenv("SPARROW_OFFLINE"));
            int workers = Math.min(2, Runtime.getRuntime().availableProcessors());
            for (var row : values) {
                boolean value = Boolean.parseBoolean((String) row.get("value"));
                if ("scan.onStart".equals(row.get("name"))) startup = value;
                else if ("scan.onlineMetadata".equals(row.get("name"))) online = value;
                else workers = Integer.parseInt((String) row.get("value"));
            }
            return new ScanSettings(startup, online, workers);
        });
    }

    Map<String, ?> response() {
        return Map.of("scanSettings", Map.of("scanOnStart", scanOnStart, "onlineMetadata", onlineMetadata, "workers", workers));
    }

    static ScanSettings set(Database db, boolean startup, boolean online, int workers) throws SQLException {
        var values = Map.of("scan.onStart", Boolean.toString(startup), "scan.onlineMetadata", Boolean.toString(online), "scan.workers", Integer.toString(workers));
        db.write(c -> {
            for (var entry : values.entrySet())
                Database.update(c, "INSERT INTO server_setting(name,value) VALUES(?,?)"
                        + " ON CONFLICT(name) DO UPDATE SET value=excluded.value", entry.getKey(), entry.getValue());
            return null;
        });
        return get(db);
    }
}
