package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Optional server-side audio output through ffplay and the server's configured audio device. */
final class Jukebox implements AutoCloseable {
    private final Database db;
    private final List<String> queue = new ArrayList<>();
    private int index = -1, offset;
    private double gain = 1;
    private long began;
    private Process process;
    private String listener;

    Jukebox(Database db) {
        this.db = db;
    }

    static boolean enabled(java.sql.Connection c) throws java.sql.SQLException {
        return Boolean.parseBoolean(ProviderSettings.value(c, "jukeboxEnabled"));
    }

    synchronized Map<String, ?> control(Context ctx, String user) throws Exception {
        if (!db.read(Jukebox::enabled)) throw new ApiError(50, "Jukebox is disabled");
        db.read(c -> {
            Accounts.requireRole(c, user, "jukebox_role");
            return null;
        });
        String action = required(ctx, "action");
        switch (action) {
            case "get", "status" -> {}
            case "add", "set" -> {
                var songs = params(ctx, "id");
                db.read(c -> Playback.entries(c, songs));
                if (action.equals("set")) {
                    String current = index >= 0 ? queue.get(index) : null;
                    queue.clear();
                    queue.addAll(songs);
                    index = current == null ? -1 : queue.indexOf(current);
                    if (process != null && index < 0 && current != null) {
                        queue.addFirst(current);
                        index = 0;
                    }
                    if (index < 0 && !queue.isEmpty()) index = 0;
                } else {
                    queue.addAll(songs);
                    if (index < 0 && !queue.isEmpty()) index = 0;
                }
            }
            case "start" -> {
                if (process == null && index >= 0) play(user);
            }
            case "stop" -> {
                offset = position();
                stopProcess();
            }
            case "skip" -> {
                int next = integer(ctx, "index", null, 0, queue.size() - 1);
                boolean playing = process != null;
                stopProcess();
                index = next;
                offset = integer(ctx, "offset", 0, 0, Integer.MAX_VALUE);
                if (playing) play(user);
            }
            case "clear" -> {
                stopProcess();
                queue.clear();
                index = -1;
                offset = 0;
            }
            case "remove" -> {
                int remove = integer(ctx, "index", null, 0, queue.size() - 1);
                boolean playing = process != null, current = remove == index;
                if (current) {
                    stopProcess();
                    offset = 0;
                }
                queue.remove(remove);
                if (queue.isEmpty()) index = -1;
                else if (remove < index) index--;
                else if (index >= queue.size()) index = queue.size() - 1;
                if (current && playing && index >= 0) play(user);
            }
            case "shuffle" -> {
                if (index >= 0) {
                    String current = queue.remove(index);
                    Collections.shuffle(queue);
                    queue.addFirst(current);
                    index = 0;
                }
            }
            case "setGain" -> {
                double volume;
                try {
                    volume = Double.parseDouble(required(ctx, "gain"));
                } catch (NumberFormatException e) {
                    throw new ApiError(10, "Invalid gain");
                }
                if (!Double.isFinite(volume) || volume < 0 || volume > 1)
                    throw new ApiError(10, "Invalid gain");
                gain = volume;
                if (process != null) {
                    offset = position();
                    String owner = listener;
                    stopProcess();
                    play(owner);
                }
            }
            default -> throw new ApiError(10, "Invalid jukebox action");
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("currentIndex", index);
        result.put("playing", process != null);
        result.put("gain", gain);
        result.put("position", position());
        if (action.equals("get")) result.put("entry", db.read(c -> Playback.entries(c, queue)));
        return Map.of(action.equals("get") ? "jukeboxPlaylist" : "jukeboxStatus", result);
    }

    private int position() {
        return process == null
                ? offset
                : (int)
                        Math.min(
                                Integer.MAX_VALUE,
                                offset + Math.max(0, System.currentTimeMillis() - began) / 1000);
    }

    private void play(String user) throws Exception {
        String id = queue.get(index);
        var track =
                db.read(c ->
                        one(
                                c,
                                "SELECT path,bytes,seconds FROM track WHERE id=? AND available=1",
                                id));
        Path path = Path.of((String) track.get("path"));
        if (!Files.isRegularFile(path)
                || !path.equals(path.toRealPath())
                || Files.size(path) != ((Number) track.get("bytes")).longValue())
            throw new Missing("Track unavailable");
        int length = ((Number) track.get("seconds")).intValue();
        offset = Math.min(offset, length);
        process =
                new ProcessBuilder(
                                "ffplay",
                                "-nodisp",
                                "-autoexit",
                                "-loglevel",
                                "error",
                                "-volume",
                                Integer.toString((int) (gain * 100)),
                                "-ss",
                                Integer.toString(offset),
                                "-protocol_whitelist",
                                "file,pipe",
                                path.toString())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        var started = process;
        began = System.currentTimeMillis();
        listener = user;
        long time = began;
        started.onExit().thenRun(() -> finished(started, user, id, time, length));
    }

    private synchronized void finished(
            Process completed, String user, String id, long time, int length) {
        if (process != completed) return;
        process = null;
        try {
            if (completed.exitValue() != 0 || !db.read(Jukebox::enabled)) return;
            if (System.currentTimeMillis() - time >= Math.min(length * 500L, 240_000L))
                db.write(c -> {
                    Catalog.scrobble(c, user, id, time);
                    return null;
                });
            offset = 0;
            if (index + 1 < queue.size()) {
                index++;
                play(user);
            }
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(Jukebox.class).warn("Jukebox playback ended", e);
        }
    }

    private void stopProcess() {
        Process previous = process;
        process = null;
        if (previous != null) previous.destroyForcibly();
    }

    @Override
    public synchronized void close() {
        stopProcess();
    }
}
