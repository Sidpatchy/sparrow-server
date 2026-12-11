package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;
import static org.junit.jupiter.api.Assertions.*;

class PlayerDiagnosticsTest {
    @TempDir Path root;

    @Test
    void reportsAreBoundedIdempotentRedactedAndReadableOnlyByAdministrators() throws Exception {
        var db = new Database(root.resolve("sparrow.sqlite"));
        Javalin app = new Server(db, Map.of("admin", "test-only", "listener", "test-only")).start("127.0.0.1", 0);
        try {
            long now = System.currentTimeMillis();
            String stamp = Instant.ofEpochMilli(now).toString() + "  ";
            String id = UUID.randomUUID().toString();
            String device = UUID.randomUUID().toString();
            var report = new LinkedHashMap<String, Object>(Map.of(
                    "id", id, "device", device, "platform", "ios", "build", "0.1.0+1016",
                    "route", "remote", "reason", "buffering", "occurredAt", now,
                    "lines", List.of(stamp + "Navigate: Library",
                            stamp + "#1 HTTP getArtists started",
                            stamp + "#1 HTTP getArtists timeout (30001 ms)",
                            stamp + "Audio buffering sustained: position=2000 ms, bufferedAhead=0 ms; pending: #2 Queue cache download",
                            stamp + "Browser audio stalled: position=1000 ms, bufferedAhead=500 ms, readyState=2; pending: none")));
            JsonNode created = submit(app, "listener", report);
            assertTrue(created.at("/diagnosticReceipt/accepted").asBoolean());
            assertTrue(submit(app, "listener", report).at("/diagnosticReceipt/accepted").asBoolean());
            assertEquals(50, request(app, "listener", "getSparrowDiagnosticReports", Map.of(), false).at("/error/code").asInt());
            assertEquals(50, request(app, "listener", "getSparrowDiagnosticReport", Map.of("id", id), false).at("/error/code").asInt());
            var list = request(app, "admin", "getSparrowDiagnosticReports", Map.of(), false).at("/diagnosticReports/report");
            assertEquals(1, list.size());
            assertEquals("listener", list.get(0).path("listener").asText());
            assertFalse(list.get(0).has("lines"));
            var detail = request(app, "admin", "getSparrowDiagnosticReport", Map.of("id", id), false).path("diagnosticReport");
            assertEquals(Responses.JSON.valueToTree(report.get("lines")), detail.path("lines"));

            var invalid = new LinkedHashMap<>(report);
            invalid.put("id", UUID.randomUUID().toString());
            invalid.put("lines", List.of(stamp + "https://private.example/rest/ping?apiKey=secret"));
            assertEquals(10, submit(app, "listener", invalid).at("/error/code").asInt());
            invalid.put("lines", List.of(stamp + "Navigate: Private Artist"));
            assertEquals(10, submit(app, "listener", invalid).at("/error/code").asInt());
            assertEquals(10, submit(app, "admin", report).at("/error/code").asInt());
            for (int i = 1; i < 12; i++) {
                report.put("id", UUID.randomUUID().toString());
                assertTrue(submit(app, "listener", report).at("/diagnosticReceipt/accepted").asBoolean());
            }
            report.put("id", UUID.randomUUID().toString());
            var limited = submit(app, "listener", report).path("diagnosticReceipt");
            assertFalse(limited.path("accepted").asBoolean());
            assertTrue(limited.path("retryAfterSeconds").asInt() > 0);
            db.write(c -> {
                update(c, "UPDATE player_diagnostic_report SET received_at=? WHERE id=?", now - PlayerDiagnostics.RETENTION_MS - 1000, id);
                return null;
            });
            assertEquals(70, request(app, "admin", "getSparrowDiagnosticReport", Map.of("id", id), false).at("/error/code").asInt());
            PlayerDiagnostics.prune(db);
            int retained = db.read(c -> ((Number) one(c, "SELECT count(*) AS n FROM player_diagnostic_report").get("n")).intValue());
            assertEquals(11, retained);
            db.write(c -> {
                for (int i = 0; i < 260; i++)
                    update(c, "INSERT INTO player_diagnostic_report VALUES(?,?,?,?,?,?,?,?,?,?)",
                            UUID.randomUUID().toString(), "listener", device, "ios", "0.1.0",
                            "remote", "manual", now, now + i, stamp + "Manual diagnostic report");
                return null;
            });
            PlayerDiagnostics.prune(db);
            int bounded = db.read(c -> ((Number) one(c, "SELECT count(*) AS n FROM player_diagnostic_report").get("n")).intValue());
            assertEquals(256, bounded);
        } finally {
            app.stop();
        }
    }

    private static JsonNode submit(Javalin app, String user, Map<String, Object> report) throws Exception {
        return request(app, user, "reportSparrowDiagnostic", Map.of("report", Responses.JSON.writeValueAsString(report)), true);
    }

    private static JsonNode request(Javalin app, String user, String method, Map<String, String> args, boolean post) throws Exception {
        var params = new LinkedHashMap<>(args);
        params.putAll(Map.of("u", user, "p", "test-only", "c", "test", "v", "1.16.1", "f", "json"));
        String encoded = params.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
        String url = "http://127.0.0.1:" + app.port() + "/rest/" + method + ".view";
        var req = HttpRequest.newBuilder(URI.create(post ? url : url + "?" + encoded));
        if (post) req.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(encoded));
        var response = HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var body = Responses.JSON.readTree(response.body());
        ApiContract.validate(method, post ? "post" : "get", body);
        return body.path("subsonic-response");
    }
}
