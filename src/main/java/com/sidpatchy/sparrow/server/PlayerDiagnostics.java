package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.ApiError;

/** Device reports are submitted voluntarily by authenticated players and are readable only by admins. */
final class PlayerDiagnostics {
    private static final long DAY = 86_400_000L;
    static final long RETENTION_MS = 14 * DAY;
    private static final int MAX_REPORTS = 256;
    private static final int MAX_PER_HOUR = 12;
    private static final int MAX_LOG_BYTES = 24 * 1024;
    private static final Set<String> PLATFORMS = Set.of("ios", "android", "desktop", "web");
    private static final Set<String> ROUTES = Set.of("local", "remote", "offline", "unknown");
    private static final Set<String> REASONS = Set.of("buffering", "request", "cache", "playback", "exception", "manual");
    private static final Set<String> PAGES = Set.of(
            "Home", "Library", "Albums", "Album", "Artist", "Artists", "Playlist", "Playlists", "Tracks",
            "Favourites", "Search", "Downloads", "Settings", "Account", "Source", "Playback", "Appearance",
            "Downloads & Cache", "About", "Debug log", "Server", "Compilations", "Soundtracks",
            "Album Genres", "Artist Genres", "Import from Plex", "Top Artists", "Top Albums", "Top Tracks",
            "Top releases by year", "Listening activity", "Listener profile", "Support",
            "Automatic diagnostics", "Server library", "Server Sonic", "Server metadata", "Server services",
            "Server player settings", "Server users", "Server diagnostics", "Genre", "Detail");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern BUILD = Pattern.compile("[A-Za-z0-9._+ -]{1,80}");
    // Reports contain the app's operation-only event format. Refuse raw exception
    // messages, URLs, and arbitrary text rather than adding them to the inbox.
    private static final Pattern EVENT = Pattern.compile(
            "(?:#[0-9]+ (?:HTTP [A-Za-z][A-Za-z0-9]{0,63}|Queue cache download|Pinned download)"
                    + " (?:started|(?:HTTP [0-9]{3}|timeout|failed|cancelled|saved [0-9]+ bytes) \\([0-9]+ ms\\))"
                    + "|Player session started|Play: queue entry [0-9]+"
                    + "|(?:Play|Pause|Next|Previous) requested|Audio loaded: (?:stream|local), position=[0-9]+ ms"
                    + "|(?:Browser audio (?:playing|waiting|stalled|error|ended)|Audio (?:buffering|advancing|buffering sustained)): "
                    + "position=[0-9]+ ms, bufferedAhead=(?:[0-9]+ ms|unknown)"
                    + "(?:, readyState=[0-9]+(?:, mediaError=[0-9]+)?)?"
                    + "|Browser audio: switching to MP3 fallback, mediaError=[0-9]+"
                    + "|Audio retry [0-9]+: position=[0-9]+ ms|Audio recovery exhausted: position=[0-9]+ ms"
                    + "|Audio retry failed|Cache transfers (?:allowed|deferred): bufferedAhead=(?:[0-9]+ ms|unknown)"
                    + "|Cache transfer retry scheduled in [0-9]+ s|Player (?:operation|playback) failed: [A-Za-z0-9_]{1,80}"
                    + "|Manual diagnostic report)"
                    + "(?:; pending: (?:none|#[0-9]+ (?:HTTP [A-Za-z][A-Za-z0-9]{0,63}|Queue cache download|Pinned download)"
                    + "(?:, (?:#[0-9]+ (?:HTTP [A-Za-z][A-Za-z0-9]{0,63}|Queue cache download|Pinned download)|\\.\\.\\.))*))?");

    private static String field(JsonNode value, String name, Pattern allowed) {
        String text = value.path(name).textValue();
        if (text == null || !allowed.matcher(text).matches()) throw new ApiError(10, "Invalid diagnostic field: " + name);
        return text;
    }

    private static String choice(JsonNode value, String name, Set<String> allowed) {
        String text = value.path(name).textValue();
        if (text == null || !allowed.contains(text)) throw new ApiError(10, "Invalid diagnostic field: " + name);
        return text;
    }

    private static boolean validLine(String line) {
        if (line == null || line.length() > 1200) return false;
        int split = line.indexOf("  ");
        if (split < 0 || split > 40) return false;
        try {
            Instant.parse(line.substring(0, split));
        } catch (RuntimeException e) {
            return false;
        }
        String event = line.substring(split + 2);
        if (event.startsWith("Navigate: ")) return PAGES.contains(event.substring(10));
        return EVENT.matcher(event).matches();
    }

    static synchronized Map<String, ?> submit(Database db, String listener, Context ctx) throws SQLException {
        MetadataEditor.requirePost(ctx);
        String body = ctx.formParam("report");
        if (body == null || body.length() > 40 * 1024) throw new ApiError(10, "Invalid diagnostic report size");
        JsonNode value;
        try {
            value = Responses.JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (IOException e) {
            throw new ApiError(10, "Invalid diagnostic report JSON");
        }
        if (value == null || !value.isObject()) throw new ApiError(10, "Invalid diagnostic report");
        String id = field(value, "id", UUID), device = field(value, "device", UUID);
        String platform = choice(value, "platform", PLATFORMS), build = field(value, "build", BUILD);
        String route = choice(value, "route", ROUTES), reason = choice(value, "reason", REASONS);
        long now = System.currentTimeMillis();
        var timestamp = value.path("occurredAt");
        if (!timestamp.isIntegralNumber() || !timestamp.canConvertToLong()
                || timestamp.longValue() < now - RETENTION_MS || timestamp.longValue() > now + 300_000)
            throw new ApiError(10, "Diagnostic report timestamp out of range");
        var lines = value.path("lines");
        if (!lines.isArray() || lines.isEmpty() || lines.size() > 120)
            throw new ApiError(10, "Invalid diagnostic timeline");
        var log = new ArrayList<String>();
        for (var line : lines) {
            String text = line.textValue();
            if (!validLine(text)) throw new ApiError(10, "Invalid diagnostic event");
            log.add(text);
        }
        String text = String.join("\n", log);
        if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_LOG_BYTES)
            throw new ApiError(10, "Diagnostic timeline too large");
        return db.write(c -> {
            prune(c, now);
            var existing = rows(c, "SELECT listener FROM player_diagnostic_report WHERE id=?", id);
            if (!existing.isEmpty()) {
                if (!listener.equals(existing.getFirst().get("listener"))) throw new ApiError(10, "Invalid report ID");
                return Map.of("diagnosticReceipt", Map.of("accepted", true));
            }
            long count = ((Number) one(c, "SELECT count(*) AS n FROM player_diagnostic_report WHERE listener=? AND received_at>?",
                    listener, now - 3_600_000).get("n")).longValue();
            if (count >= MAX_PER_HOUR)
                return Map.of("diagnosticReceipt", Map.of("accepted", false, "retryAfterSeconds", 3600));
            update(c, """
                    INSERT INTO player_diagnostic_report(id,listener,device,platform,build,route,reason,occurred_at,received_at,log)
                    VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING
                    """, id, listener, device, platform, build, route, reason, timestamp.longValue(), now, text);
            prune(c, now);
            return Map.of("diagnosticReceipt", Map.of("accepted", true));
        });
    }

    static void prune(Database db) throws SQLException {
        db.write(c -> { prune(c, System.currentTimeMillis()); return null; });
    }

    private static void prune(Connection c, long now) throws SQLException {
        update(c, "DELETE FROM player_diagnostic_report WHERE received_at<?", now - RETENTION_MS);
        update(c, """
                DELETE FROM player_diagnostic_report WHERE id IN (
                    SELECT id FROM player_diagnostic_report ORDER BY received_at DESC,id DESC
                    LIMIT 2147483647 OFFSET ?
                )
                """, MAX_REPORTS);
    }

    private static Map<String, Object> summary(Map<String, Object> row) {
        var result = new LinkedHashMap<String, Object>();
        for (String key : List.of("id", "listener", "device", "platform", "build", "route", "reason"))
            result.put(key, row.get(key));
        result.put("occurredAt", row.get("occurred_at"));
        result.put("receivedAt", row.get("received_at"));
        return result;
    }

    static Map<String, ?> list(Database db, int limit, int offset) throws SQLException {
        long cutoff = System.currentTimeMillis() - RETENTION_MS;
        return db.read(c -> Map.of("diagnosticReports", Map.of("report",
                rows(c, "SELECT id,listener,device,platform,build,route,reason,occurred_at,received_at FROM player_diagnostic_report"
                        + " WHERE received_at>=? ORDER BY received_at DESC,id DESC LIMIT ? OFFSET ?", cutoff, limit, offset)
                        .stream().map(PlayerDiagnostics::summary).toList())));
    }

    static Map<String, ?> get(Database db, String id) throws SQLException {
        if (!UUID.matcher(id).matches()) throw new ApiError(10, "Invalid report ID");
        return db.read(c -> {
            var matches = rows(c, "SELECT * FROM player_diagnostic_report WHERE id=? AND received_at>=?",
                    id, System.currentTimeMillis() - RETENTION_MS);
            if (matches.isEmpty()) throw new Server.ApiError(70, "Report not found");
            var row = matches.getFirst();
            var report = summary(row);
            report.put("lines", ((String) row.get("log")).lines().toList());
            return Map.of("diagnosticReport", report);
        });
    }
}
