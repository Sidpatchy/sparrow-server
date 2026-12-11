package com.sidpatchy.sparrow.server;

import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class Database {
    private static final int APPLICATION_ID = 0x53505257; // SPRW
    private final String url;
    private final boolean postgres;
    private final Path keyPath;
    final BackgroundWork background = new BackgroundWork();

    Database(Path path) throws IOException, SQLException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        url = "jdbc:sqlite:" + path.toAbsolutePath();
        postgres = false;
        keyPath = path.toAbsolutePath().resolveSibling(path.getFileName() + ".key");
        {
            var schema = script("schema.sql");
            var additions = script("schema-v2.sql");
            var v3 = script("schema-v3.sql");
            var v4 = script("schema-v4.sql");
            var v5 = script("schema-v5.sql");
            var v6 = script("schema-v6.sql");
            var v7 = script("schema-v7.sql");
            var v8 = script("schema-v8.sql");
            var v9 = script("schema-v9.sql");
            var v10 = script("schema-v10.sql");
            var v11 = script("schema-v11.sql");
            var v12 = script("schema-v12.sql");
            var v13 = script("schema-v13.sql");
            var v14 = script("schema-v14.sql");
            var v15 = script("schema-v15.sql");
            var v16 = script("schema-v16.sql");
            var v17 = script("schema-v17.sql");
            write(connection -> {
                int version = (int) one(connection, "PRAGMA user_version").get("user_version");
                if (version == 0) {
                    if (!rows(connection, "SELECT name FROM sqlite_schema WHERE type='table'")
                            .isEmpty()) {
                        throw new SQLException("Refusing to initialize a nonempty database");
                    }
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(schema);
                        protectHistory(connection, "listen", false);
                    }
                    update(connection, "PRAGMA application_id=" + APPLICATION_ID);
                    update(connection, "PRAGMA user_version=1");
                } else {
                    checkFormat(connection);
                }
                if (version < 2) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(additions);
                        protectHistory(connection, "plex_event", false);
                        migration.executeUpdate("PRAGMA user_version=2");
                    }
                }
                if (version < 3) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v3);
                        protectHistory(connection, "podcast_listen", false);
                        update(
                                connection,
                                "UPDATE catalog_state SET modified=?",
                                System.currentTimeMillis());
                        migration.executeUpdate("PRAGMA user_version=3");
                    }
                }
                if (version < 4) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v4);
                        migration.executeUpdate("PRAGMA user_version=4");
                    }
                }
                if (version < 5) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v5);
                        migration.executeUpdate("PRAGMA user_version=5");
                    }
                }
                if (version < 6) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v6);
                        migration.executeUpdate("PRAGMA user_version=6");
                    }
                }
                if (version < 7) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v7);
                        migration.executeUpdate("PRAGMA user_version=7");
                    }
                }
                if (version < 8) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v8);
                        migration.executeUpdate("PRAGMA user_version=8");
                    }
                }
                if (version < 9) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v9);
                        migration.executeUpdate("PRAGMA user_version=9");
                    }
                }
                if (version < 10) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v10);
                        migration.executeUpdate("PRAGMA user_version=10");
                    }
                }
                if (version < 11) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v11);
                        migration.executeUpdate("PRAGMA user_version=11");
                    }
                }
                if (version < 12) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v12);
                        migration.executeUpdate("PRAGMA user_version=12");
                    }
                }
                if (version < 13) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v13);
                        migration.executeUpdate("PRAGMA user_version=13");
                    }
                }
                if (version < 14) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v14);
                        migration.executeUpdate("UPDATE sonic_station SET anchor_id=json_extract(state,'$.anchor.track.id')");
                        migration.executeUpdate("PRAGMA user_version=14");
                    }
                }
                if (version < 15) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v15);
                        migration.executeUpdate("PRAGMA user_version=15");
                    }
                }
                if (version < 16) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v16);
                        migration.executeUpdate("PRAGMA user_version=16");
                    }
                }
                if (version < 17) {
                    try (var migration = connection.createStatement()) {
                        migration.executeUpdate(v17);
                        migration.executeUpdate("PRAGMA user_version=17");
                    }
                }
                return null;
            });
        }
        try (var connection = open(true);
                var statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
        }
    }

    Database(String postgresUrl) throws SQLException, IOException {
        if (!postgresUrl.startsWith("jdbc:postgresql:"))
            throw new IllegalArgumentException("Expected a PostgreSQL JDBC URL");
        url = postgresUrl;
        postgres = true;
        keyPath = Path.of("data/postgres.key").toAbsolutePath();
        var schema = script("schema.sql");
        var additions = script("schema-v2.sql");
        var v3 = script("schema-v3.sql");
        var v4 = script("schema-v4.sql");
        var v5 = script("schema-v5.sql");
        var v6 = script("schema-v6.sql");
        var v7 = script("schema-v7.sql");
        var v8 = script("schema-v8.sql");
        var v9 = script("schema-v9.sql");
        var v10 = script("schema-v10.sql");
        var v11 = script("schema-v11.sql");
        var v12 = script("schema-v12.sql");
        var v13 = script("schema-v13.sql");
        var v14 = script("schema-v14.sql");
        var v15 = script("schema-v15.sql");
        var v16 = script("schema-v16.sql");
        var v17 = script("schema-v17.sql");
        write(c -> {
            try (var s = c.createStatement()) {
                if (rows(
                                c,
                                "SELECT 1 FROM information_schema.tables WHERE"
                                        + " table_schema=current_schema() AND"
                                        + " table_name='sparrow_schema'")
                        .isEmpty()) {
                    s.executeUpdate(schema);
                    s.executeUpdate(additions);
                    s.executeUpdate("CREATE TABLE sparrow_schema(version INTEGER PRIMARY KEY)");
                    s.executeUpdate("INSERT INTO sparrow_schema VALUES(2)");
                    protectHistory(c, "listen", true);
                    protectHistory(c, "plex_event", true);
                }
                int version =
                        ((Number) one(c, "SELECT version FROM sparrow_schema").get("version"))
                                .intValue();
                if (version == 2) {
                    s.executeUpdate(v3);
                    protectHistory(c, "podcast_listen", true);
                    update(c, "UPDATE catalog_state SET modified=?", System.currentTimeMillis());
                    s.executeUpdate("UPDATE sparrow_schema SET version=3");
                    version = 3;
                }
                if (version == 3) {
                    s.executeUpdate(v4);
                    s.executeUpdate("UPDATE sparrow_schema SET version=4");
                    version = 4;
                }
                if (version == 4) {
                    s.executeUpdate(v5);
                    s.executeUpdate("UPDATE sparrow_schema SET version=5");
                    version = 5;
                }
                if (version == 5) {
                    s.executeUpdate(v6);
                    s.executeUpdate("UPDATE sparrow_schema SET version=6");
                    version = 6;
                }
                if (version == 6) {
                    s.executeUpdate(v7);
                    s.executeUpdate("UPDATE sparrow_schema SET version=7");
                    version = 7;
                }
                if (version == 7) {
                    s.executeUpdate(v8);
                    s.executeUpdate("UPDATE sparrow_schema SET version=8");
                    version = 8;
                }
                if (version == 8) {
                    s.executeUpdate(v9);
                    s.executeUpdate("UPDATE sparrow_schema SET version=9");
                    version = 9;
                }
                if (version == 9) {
                    s.executeUpdate(v10);
                    s.executeUpdate("UPDATE sparrow_schema SET version=10");
                    version = 10;
                }
                if (version == 10) {
                    s.executeUpdate(v11);
                    s.executeUpdate("UPDATE sparrow_schema SET version=11");
                    version = 11;
                }
                if (version == 11) {
                    s.executeUpdate(v12);
                    s.executeUpdate("UPDATE sparrow_schema SET version=12");
                    version = 12;
                }
                if (version == 12) {
                    s.executeUpdate(v13);
                    s.executeUpdate("UPDATE sparrow_schema SET version=13");
                    version = 13;
                }
                if (version == 13) {
                    s.executeUpdate(v14);
                    s.executeUpdate("UPDATE sonic_station SET anchor_id=state::json->'anchor'->'track'->>'id'");
                    s.executeUpdate("UPDATE sparrow_schema SET version=14");
                    version = 14;
                }
                if (version == 14) {
                    s.executeUpdate(v15);
                    s.executeUpdate("UPDATE sparrow_schema SET version=15");
                    version = 15;
                }
                if (version == 15) {
                    s.executeUpdate(v16);
                    s.executeUpdate("UPDATE sparrow_schema SET version=16");
                    version = 16;
                }
                if (version == 16) {
                    s.executeUpdate(v17);
                    s.executeUpdate("UPDATE sparrow_schema SET version=17");
                } else if (version != 17) throw new SQLException("Unsupported PostgreSQL schema");
            }
            return null;
        });
    }

    Path keyPath() {
        return keyPath;
    }

    private static String script(String name) throws IOException {
        try (var input = Objects.requireNonNull(Database.class.getResourceAsStream("/" + name))) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void protectHistory(Connection c, String table, boolean pg) throws SQLException {
        try (var s = c.createStatement()) {
            if (pg) {
                s.executeUpdate(
                        """
                        CREATE OR REPLACE FUNCTION sparrow_immutable() RETURNS trigger LANGUAGE plpgsql AS
                        $$ BEGIN RAISE EXCEPTION 'Listening history is append-only'; END $$
                        """);
                s.executeUpdate(
                        "CREATE TRIGGER immutable_"
                                + table
                                + " BEFORE UPDATE OR DELETE OR TRUNCATE ON "
                                + table
                                + " FOR EACH STATEMENT EXECUTE FUNCTION sparrow_immutable()");
            } else {
                for (String op : List.of("UPDATE", "DELETE")) {
                    s.executeUpdate(
                            "CREATE TRIGGER immutable_"
                                    + table
                                    + "_"
                                    + op
                                    + " BEFORE "
                                    + op
                                    + " ON "
                                    + table
                                    + " BEGIN SELECT RAISE(ABORT,'Listening history is"
                                    + " append-only'); END");
                }
            }
        }
    }

    private Connection open(boolean write) throws SQLException {
        if (postgres) {
            var props = new java.util.Properties();
            if (System.getenv("PGUSER") != null) props.setProperty("user", System.getenv("PGUSER"));
            if (System.getenv("PGPASSWORD") != null)
                props.setProperty("password", System.getenv("PGPASSWORD"));
            return DriverManager.getConnection(url, props);
        }
        var config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(10_000);
        config.setTransactionMode(
                write
                        ? SQLiteConfig.TransactionMode.IMMEDIATE
                        : SQLiteConfig.TransactionMode.DEFERRED);
        return DriverManager.getConnection(url, config.toProperties());
    }

    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    <T> T read(Work<T> work) throws SQLException {
        return transaction(false, work);
    }

    <T> T write(Work<T> work) throws SQLException {
        return transaction(true, work);
    }

    private <T> T transaction(boolean write, Work<T> work) throws SQLException {
        try (var connection = open(write)) {
            if (postgres && !write)
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                if (postgres && write) rows(connection, "SELECT pg_advisory_xact_lock(1397772887)");
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    static void copySnapshot(Path source, Path destination) throws SQLException, IOException {
        try (var connection = readOnly(source)) {
            checkIntegrity(connection);
            snapshot(connection, destination);
        }
    }

    static void verify(Path source) throws SQLException, IOException {
        try (var connection = readOnly(source)) {
            checkIntegrity(connection);
        }
    }

    // PostgreSQL snapshots use the same standalone SQLite file as local backups.
    void exportSnapshot(Path target) throws IOException, SQLException {
        Files.createFile(target);
        try {
            transfer(this, new Database(target));
            verify(target);
        } catch (IOException | SQLException | RuntimeException e) {
            Files.deleteIfExists(target);
            throw e;
        }
    }

    void importSnapshot(Path source) throws IOException, SQLException {
        Path staging = Files.createTempDirectory("sparrow-restore");
        Path copy = staging.resolve("snapshot.sqlite");
        try {
            copySnapshot(source, copy);
            transfer(new Database(copy), this);
        } finally {
            Files.deleteIfExists(copy);
            Files.deleteIfExists(staging);
        }
    }

    private static void transfer(Database source, Database target) throws SQLException {
        source.read(from ->
                target.write(to -> {
                    for (String table :
                            List.of(
                                    "artist",
                                    "artist_merge",
                                    "album_group",
                                    "edition",
                                    "edition_art",
                                    "edition_art_override",
                                    "artist_art",
                                    "artist_art_override",
                                    "artwork_option",
                                    "metadata_override",
                                    "metadata_match",
                                    "track",
                                    "track_lyrics_cache",
                                    "track_waveform",
                                    "sonic_analysis",
                                    "sonic_job",
                                    "sonic_station",
                                    "sonic_radio_batch",
                                    "taste_reset",
                                    "taste_reset_retry",
                                    "taste_event",
                                    "preference",
                                    "listen",
                                    "plex_account",
                                    "plex_event",
                                    "plex_link",
                                    "plex_setting",
                                    "plex_music_item",
                                    "plex_activity",
                                    "plex_snapshot",
                                    "plex_snapshot_chunk",
                                    "plex_playlist",
                                    "plex_entry",
                                    "annotation",
                                    "playlist",
                                    "playlist_entry",
                                    "play_queue",
                                    "bookmark",
                                    "now_playing",
                                    "account",
                                    "api_key",
                                    "oidc_identity",
                                    "oidc_credential",
                                    "web_session",
                                    "player_diagnostic_report",
                                     "server_setting",
                                     "scan_checkpoint",
                                     "scan_report",
                                    "station",
                                    "chat_message",
                                    "media_share",
                                    "podcast_channel",
                                    "podcast_episode",
                                    "podcast_listen")) {
                        if (!rows(to, "SELECT 1 FROM " + table + " LIMIT 1").isEmpty()) {
                            throw new SQLException("Restore requires an empty Sparrow database");
                        }
                        try (var query = from.createStatement()) {
                            int batchSize = table.equals("plex_snapshot_chunk") ? 4 : 500;
                            query.setFetchSize(batchSize);
                            try (var data = query.executeQuery("SELECT * FROM " + table)) {
                                var meta = data.getMetaData();
                                var columns = new ArrayList<String>();
                                for (int i = 1; i <= meta.getColumnCount(); i++)
                                    columns.add(meta.getColumnName(i));
                                var places = java.util.Collections.nCopies(columns.size(), "?");
                                try (var insert =
                                        to.prepareStatement(
                                                "INSERT INTO "
                                                        + table
                                                        + "("
                                                        + String.join(",", columns)
                                                        + ") VALUES("
                                                        + String.join(",", places)
                                                        + ")")) {
                                    int pending = 0;
                                    while (data.next()) {
                                        for (int i = 1; i <= columns.size(); i++)
                                            insert.setObject(i, data.getObject(i));
                                        insert.addBatch();
                                        if (++pending == batchSize) {
                                            insert.executeBatch();
                                            pending = 0;
                                        }
                                    }
                                    if (pending > 0) insert.executeBatch();
                                }
                            }
                        }
                    }
                    update(to, "UPDATE catalog_state SET revision=revision+1");
                    return null;
                }));
    }

    private static Connection readOnly(Path file) throws SQLException, IOException {
        var config = new SQLiteConfig();
        config.setReadOnly(true);
        return DriverManager.getConnection(
                "jdbc:sqlite:" + file.toRealPath(), config.toProperties());
    }

    private static void checkFormat(Connection connection) throws SQLException {
        if (!one(connection, "PRAGMA application_id").get("application_id").equals(APPLICATION_ID)
                || !List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17)
                        .contains(one(connection, "PRAGMA user_version").get("user_version"))) {
            throw new SQLException("Not a supported Sparrow database");
        }
    }

    private static void checkIntegrity(Connection connection) throws SQLException {
        checkFormat(connection);
        if (!one(connection, "PRAGMA integrity_check").get("integrity_check").equals("ok")
                || !rows(connection, "PRAGMA foreign_key_check").isEmpty()) {
            throw new SQLException("Database integrity check failed");
        }
    }

    private static void snapshot(Connection source, Path destination)
            throws SQLException, IOException {
        // Reserve the target so a backup or restore cannot overwrite an existing history.
        Files.createFile(destination);
        try {
            update(source, "VACUUM INTO ?", destination.toAbsolutePath().toString());
            verify(destination);
        } catch (SQLException | IOException e) {
            Files.deleteIfExists(destination);
            throw e;
        }
    }

    static int update(Connection db, String sql, Object... args) throws SQLException {
        try (var statement = prepare(db, sql, args)) {
            return statement.executeUpdate();
        }
    }

    static List<Map<String, Object>> rows(Connection db, String sql, Object... args)
            throws SQLException {
        try (var statement = prepare(db, sql, args);
                var result = statement.executeQuery()) {
            var rows = new ArrayList<Map<String, Object>>();
            var fields = result.getMetaData();
            while (result.next()) {
                var row = new LinkedHashMap<String, Object>();
                for (int i = 1; i <= fields.getColumnCount(); i++) {
                    Object value = result.getObject(i);
                    if (value != null) row.put(fields.getColumnLabel(i), value);
                }
                rows.add(row);
            }
            return rows;
        }
    }

    static Map<String, Object> one(Connection db, String sql, Object... args) throws SQLException {
        return rows(db, sql, args).stream()
                .findFirst()
                .orElseThrow(() -> new Missing("Item not found"));
    }

    private static PreparedStatement prepare(Connection db, String sql, Object[] args)
            throws SQLException {
        var statement = db.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        } catch (SQLException e) {
            statement.close();
            throw e;
        }
    }

    static final class Missing extends RuntimeException {
        Missing(String message) {
            super(message);
        }
    }
}
