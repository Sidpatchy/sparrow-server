package com.sidpatchy.sparrow.server;

import io.javalin.http.Context;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.function.UnaryOperator;

/** Single HTTP byte ranges over a file, including suffix and open-ended ranges. */
final class RawStream {
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d*)-(\\d*)", Pattern.CASE_INSENSITIVE);

    static void send(Context ctx, Path path, String mime) throws IOException {
        send(ctx, path, mime, UnaryOperator.identity());
    }

    static void send(Context ctx, Path path, String mime, UnaryOperator<InputStream> wrap) throws IOException {
        long size = Files.size(path);
        long start = 0, end = size - 1;
        String header = ctx.header("Range");
        ctx.header("Accept-Ranges", "bytes");
        if (header != null) {
            var match = RANGE.matcher(header.strip());
            // Unsupported units, multiple ranges and malformed ranges may be ignored.
            if (match.matches() && !(match.group(1).isEmpty() && match.group(2).isEmpty())) {
                boolean suffix = match.group(1).isEmpty();
                start = suffix ? Math.max(0, size - number(match.group(2))) : number(match.group(1));
                end = suffix || match.group(2).isEmpty() ? size - 1 : Math.min(size - 1, number(match.group(2)));
                if (start > end) {
                    ctx.status(416).header("Content-Range", "bytes */" + size);
                    return;
                }
                ctx.status(206).header("Content-Range", "bytes " + start + "-" + end + "/" + size);
            }
        }
        long length = end - start + 1;
        var input = Files.newInputStream(path);
        InputStream response = input;
        try {
            input.skipNBytes(start);
            ctx.contentType(mime).header("Content-Length", Long.toString(length));
            var range = new FilterInputStream(input) {
                private long remaining = length;

                @Override public int read() throws IOException {
                    if (remaining == 0) return -1;
                    int value = super.read();
                    if (value >= 0) remaining--;
                    return value;
                }

                @Override public int read(byte[] buffer, int offset, int count) throws IOException {
                    if (count == 0) return 0;
                    if (remaining == 0) return -1;
                    int n = super.read(buffer, offset, (int) Math.min(count, remaining));
                    if (n > 0) remaining -= n;
                    return n;
                }
            };
            response = wrap.apply(range);
            ctx.result(response);
        } catch (IOException | RuntimeException e) {
            response.close();
            throw e;
        }
    }

    private static long number(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException tooLarge) {
            return Long.MAX_VALUE;
        }
    }
}
