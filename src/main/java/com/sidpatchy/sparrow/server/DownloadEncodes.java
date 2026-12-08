package com.sidpatchy.sparrow.server;

import com.sidpatchy.sparrow.server.Server.ApiError;

import io.javalin.http.Context;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/** Complete, seekable download files. Serializing cache misses also bounds encoder CPU usage. */
final class DownloadEncodes {
    private static final long LIMIT = 4L << 30;
    private final LinkedHashMap<String, Path> files = new LinkedHashMap<>(16, .75f, true);
    private Path directory;
    private long bytes;

    synchronized void send(Context ctx, Path source, String hash, String format, int kbps)
            throws Exception {
        String codec =
                switch (format) {
                    case "opus" -> "libopus";
                    case "mp3" -> "libmp3lame";
                    default -> throw new ApiError(10, "Choose opus or mp3");
                };
        String key = hash + ":" + format + ":" + kbps;
        Path file = files.get(key);
        if (file == null) {
            if (directory == null) directory = Files.createTempDirectory("sparrow-downloads-");
            file = Files.createTempFile(directory, "audio-", "." + format);
            try {
                var process =
                        Audio.ffmpeg(
                                source,
                                "-ac",
                                "2",
                                "-c:a",
                                codec,
                                "-b:a",
                                kbps + "k",
                                "-f",
                                format,
                                "-y",
                                file.toString());
                try {
                    if (!process.waitFor(30, TimeUnit.MINUTES) || process.exitValue() != 0)
                        throw new IOException("Download encoding failed");
                } finally {
                    process.destroyForcibly();
                }
                long size = Files.size(file);
                if (size <= 0) throw new IOException("Empty encoded download");
                if (size > LIMIT) {
                    RawStream.send(ctx, file, Catalog.mime(format));
                    return;
                }
                while (bytes + size > LIMIT) {
                    var oldest = files.firstEntry();
                    long length = Files.size(oldest.getValue());
                    Files.delete(oldest.getValue());
                    bytes -= length;
                    files.pollFirstEntry();
                }
                bytes += size;
                files.put(key, file);
            } finally {
                if (!files.containsKey(key)) Files.deleteIfExists(file);
            }
        }
        RawStream.send(ctx, file, Catalog.mime(format));
    }

    synchronized void close() {
        try {
            for (Path path : files.values()) Files.deleteIfExists(path);
            if (directory != null) Files.deleteIfExists(directory);
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(DownloadEncodes.class)
                    .warn("Download cache cleanup failed", failure);
        }
    }
}
