package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/** Audio-only HLS VOD. Random short-lived capability URLs authorize only the generated stream. */
final class Hls implements AutoCloseable {
    private record Stream(String user, Path directory, long expires) {}

    private final Database db;
    private final Podcasts podcasts;
    private final TransferGovernor transfers;
    private final Map<String, Stream> streams = new ConcurrentHashMap<>();
    private final Semaphore generators = new Semaphore(2);

    Hls(Database db, Podcasts podcasts, TransferGovernor transfers) {
        this.db = db;
        this.podcasts = podcasts;
        this.transfers = transfers;
    }

    void start(Context ctx, String user) throws Exception {
        var track = db.read(c -> media(c, podcasts, required(ctx, "id")));
        Path path = Path.of((String) track.get("path"));
        if (!Files.isRegularFile(path)
                || !path.equals(path.toRealPath())
                || Files.size(path) != ((Number) track.get("bytes")).longValue())
            throw new Missing("Track unavailable");
        int cap = db.read(c -> ((Number) Accounts.account(c, user).get("max_bitrate")).intValue());
        var rates = new TreeSet<Integer>();
        var requested = params(ctx, "bitRate");
        if (requested.isEmpty()) requested = List.of("192");
        if (requested.size() > 8) throw new ApiError(10, "At most eight HLS variants");
        for (String value : requested) {
            int rate;
            try {
                rate = Integer.parseInt(value.split("@", 2)[0]);
            } catch (NumberFormatException e) {
                throw new ApiError(10, "Invalid bitRate");
            }
            if (rate < 16 || rate > 4096) throw new ApiError(10, "Invalid bitRate");
            rates.add(Math.min(rate, cap > 0 ? cap : 320));
        }
        prune();
        if (streams.size() > 64 || !generators.tryAcquire())
            throw new ApiError(0, "HLS generation busy; retry shortly");
        var ids = new ArrayList<String>();
        try {
            var master = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n");
            for (int rate : rates) {
                String token = UUID.randomUUID().toString();
                Path directory = Files.createTempDirectory("sparrow-hls-");
                streams.put(
                        token,
                        new Stream(user, directory, System.currentTimeMillis() + 7_200_000L));
                ids.add(token);
                var process =
                        Audio.ffmpegForPlayback(
                                path,
                                "-c:a",
                                "aac",
                                "-b:a",
                                rate + "k",
                                "-ac",
                                "2",
                                "-f",
                                "hls",
                                "-hls_time",
                                "6",
                                "-hls_playlist_type",
                                "vod",
                                "-hls_segment_filename",
                                directory.resolve("segment-%06d.ts").toString(),
                                directory.resolve("index.m3u8").toString());
                try {
                    if (process.waitFor() != 0)
                        throw new IOException("FFmpeg HLS generation failed");
                } finally {
                    process.destroyForcibly();
                }
                master.append("#EXT-X-STREAM-INF:BANDWIDTH=")
                        .append(rate * 1000L + 16000)
                        .append(",CODECS=\"mp4a.40.2\"\n")
                        .append("hls/")
                        .append(token)
                        .append("/index.m3u8\n");
            }
            ctx.header("Cache-Control", "private, no-store")
                    .contentType("application/vnd.apple.mpegurl")
                    .result(master.toString());
        } catch (Exception failure) {
            for (String id : ids) remove(id);
            throw failure;
        } finally {
            generators.release();
        }
    }

    void segment(Context ctx) throws Exception {
        String token = ctx.pathParam("token"), file = ctx.pathParam("file");
        var stream = streams.get(token);
        if (stream == null
                || stream.expires < System.currentTimeMillis()
                || !file.matches("index\\.m3u8|segment-\\d{6}\\.ts")) {
            ctx.status(404);
            return;
        }
        boolean allowed =
                db.read(c ->
                        !rows(
                                        c,
                                        "SELECT 1 FROM account WHERE username=? AND active=1 AND"
                                            + " stream=1",
                                        stream.user)
                                .isEmpty());
        if (!allowed) {
            ctx.status(403);
            return;
        }
        Path path = stream.directory.resolve(file);
        if (!Files.isRegularFile(path)) {
            ctx.status(404);
            return;
        }
        ctx.header("Cache-Control", "private, no-store");
        RawStream.send(
                ctx, path, file.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/mp2t",
                input -> transfers.playback(db.background.prioritize(input)));
    }

    private void prune() {
        long now = System.currentTimeMillis();
        for (var e : streams.entrySet()) if (e.getValue().expires < now) remove(e.getKey());
    }

    private void remove(String token) {
        var stream = streams.remove(token);
        if (stream != null)
            try (var files = Files.list(stream.directory)) {
                for (var file : files.toList()) Files.deleteIfExists(file);
                Files.deleteIfExists(stream.directory);
            } catch (IOException e) {
                org.slf4j.LoggerFactory.getLogger(Hls.class).warn("Cannot remove HLS cache", e);
            }
    }

    @Override
    public void close() {
        for (String token : streams.keySet()) remove(token);
    }
}
