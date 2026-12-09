package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

record Lyrics(String genre, String plain, String synced, List<Layer> layers) {
    record Layer(String lang, String kind, String text) {}

    private static final Pattern TIME = Pattern.compile("\\[(\\d+):(\\d{2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern CUE = Pattern.compile("<(\\d+):(\\d{2})(?:[.:](\\d{1,3}))?>");
    private static final Pattern OFFSET = Pattern.compile("(?im)^\\[offset:([+-]?\\d+)]");

    static Lyrics read(Path path) throws Exception {
        var opus = OpusTags.supports(path) ? OpusTags.read(path) : null;
        var tag = opus == null ? AudioFileIO.read(path.toFile()).getTag() : null;
        String genre = opus != null ? opus.text("GENRE") : tag == null ? null : tag.getFirst(FieldKey.GENRE);
        String plain = opus != null ? opus.text("LYRICS") : tag == null ? null : tag.getFirst(FieldKey.LYRICS);
        String name = path.getFileName().toString();
        String stem = name.substring(0, name.lastIndexOf('.'));
        Path sidecar = path.resolveSibling(stem + ".lrc");
        String synced = null;
        if (Files.isRegularFile(sidecar, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.size(sidecar) <= 1024 * 1024) synced = Files.readString(sidecar);
        if (plain != null && TIME.matcher(plain).find() && synced == null) {
            synced = plain;
            plain = null;
        }
        var layers = new ArrayList<Layer>();
        var variant =
                Pattern.compile(
                        Pattern.quote(stem)
                                + "\\.([A-Za-z]{2,3}(?:-[A-Za-z0-9]+)?)(?:\\.(main|translation|pronunciation))?\\.lrc");
        try (var files = Files.list(path.getParent())) {
            for (Path candidate : files.sorted().toList()) {
                var match = variant.matcher(candidate.getFileName().toString());
                if (match.matches()
                        && Files.isRegularFile(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.size(candidate) <= 1024 * 1024)
                    layers.add(
                            new Layer(
                                    match.group(1),
                                    Objects.requireNonNullElse(match.group(2), "main"),
                                    Files.readString(candidate)));
            }
        }
        return new Lyrics(blank(genre), blank(plain), blank(synced), layers);
    }

    private static String blank(String text) {
        return text == null || text.isBlank() ? null : text;
    }

    static Map<String, ?> fetch(Connection c, String method, Context ctx) throws SQLException {
        boolean structured = method.equals("getLyricsBySongId");
        List<Map<String, Object>> results;
        if (structured)
            results =
                    rows(
                            c,
                            "SELECT title,artist,lyrics,lyrics_synced,lyrics_layers FROM track"
                                + " WHERE id=?",
                            required(ctx, "id"));
        else
            results =
                    rows(
                            c,
                            """
                            SELECT title,artist,lyrics,lyrics_synced,lyrics_layers FROM track WHERE available=1 AND (lyrics IS NOT NULL OR lyrics_synced IS NOT NULL OR lyrics_layers IS NOT NULL)
                            AND (cast(? AS TEXT) IS NULL OR lower(artist)=lower(?)) AND (cast(? AS TEXT) IS NULL OR lower(title)=lower(?))
                            ORDER BY id LIMIT 1
                            """,
                            param(ctx, "artist"),
                            param(ctx, "artist"),
                            param(ctx, "title"),
                            param(ctx, "title"));
        if (results.isEmpty()) {
            if (structured) throw new Missing("Track not found");
            return Map.of("lyrics", Map.of("value", ""));
        }
        var song = results.getFirst();
        String plain = (String) song.get("lyrics"), synced = (String) song.get("lyrics_synced");
        boolean enhanced = structured && flag(ctx, "enhanced", false);
        var list = new ArrayList<Map<String, Object>>();
        if (synced != null) list.add(layer(new Layer("und", "main", synced), song, enhanced));
        if (plain != null) list.add(layer(new Layer("und", "main", plain), song, enhanced));
        if (song.get("lyrics_layers") instanceof String raw)
            try {
                List<Layer> variants =
                        Responses.JSON.readValue(
                                raw, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                for (var variant : variants)
                    if (enhanced || variant.kind().equals("main"))
                        list.add(layer(variant, song, enhanced));
            } catch (java.io.IOException e) {
                throw new SQLException("Invalid lyric layers", e);
            }
        if (!structured) {
            String text = plain;
            if (text == null && !list.isEmpty()) {
                @SuppressWarnings("unchecked")
                var lines = (List<Map<String, Object>>) list.getFirst().get("line");
                text = String.join("\n", lines.stream().map(m -> (String) m.get("value")).toList());
            }
            return Map.of(
                    "lyrics",
                    Map.of(
                            "value",
                            Objects.toString(text, ""),
                            "artist",
                            song.get("artist"),
                            "title",
                            song.get("title")));
        }
        return Map.of("lyricsList", Map.of("structuredLyrics", list));
    }

    private record Timed(long start, String value, List<Map<String, Object>> cues) {}

    private static Map<String, Object> layer(
            Layer source, Map<String, Object> song, boolean enhanced) {
        var timed = new ArrayList<Timed>();
        long offset = 0;
        String text = source.text();
        {
            var directive = OFFSET.matcher(text);
            if (directive.find())
                try {
                    offset = Long.parseLong(directive.group(1));
                } catch (NumberFormatException ignored) {
                }
            for (String line : text.split("\\R")) {
                var match = TIME.matcher(line);
                var starts = new ArrayList<Long>();
                int end = 0;
                while (match.find()) {
                    try {
                        starts.add(time(match));
                        end = match.end();
                    } catch (ArithmeticException | NumberFormatException ignored) {
                    }
                }
                String lineText = line.substring(end);
                String clean = CUE.matcher(lineText).replaceAll("");
                var cues =
                        enhanced && starts.size() == 1
                                ? cues(lineText)
                                : List.<Map<String, Object>>of();
                for (long start : starts) timed.add(new Timed(start, clean, cues));
            }
            timed.sort(Comparator.comparingLong(Timed::start));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("lang", source.lang());
        result.put("synced", !timed.isEmpty());
        result.put("displayArtist", song.get("artist"));
        result.put("displayTitle", song.get("title"));
        if (enhanced) result.put("kind", source.kind());
        if (timed.isEmpty())
            result.put(
                    "line",
                    Arrays.stream(text.split("\\R", -1)).map(s -> Map.of("value", s)).toList());
        else {
            result.put("offset", offset);
            result.put(
                    "line",
                    timed.stream()
                            .map(l -> Map.of("start", l.start(), "value", l.value()))
                            .toList());
            if (enhanced) {
                var cueLines = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < timed.size(); i++) {
                    Timed l = timed.get(i);
                    if (!l.cues().isEmpty())
                        cueLines.add(Map.of("index", i, "value", l.value(), "cue", l.cues()));
                }
                if (!cueLines.isEmpty()) result.put("cueLine", cueLines);
            }
        }
        return result;
    }

    private static long time(java.util.regex.Matcher match) {
        long time =
                Math.addExact(
                        Math.multiplyExact(Long.parseLong(match.group(1)), 60000),
                        Long.parseLong(match.group(2)) * 1000);
        return match.group(3) == null
                ? time
                : Math.addExact(time, Long.parseLong((match.group(3) + "00").substring(0, 3)));
    }

    private static List<Map<String, Object>> cues(String raw) {
        var matcher = CUE.matcher(raw);
        var result = new ArrayList<Map<String, Object>>();
        var markerPositions = new ArrayList<Integer>();
        var contentPositions = new ArrayList<Integer>();
        var times = new ArrayList<Long>();
        while (matcher.find()) {
            try {
                times.add(time(matcher));
            } catch (ArithmeticException | NumberFormatException e) {
                return List.of();
            }
            markerPositions.add(matcher.start());
            contentPositions.add(matcher.end());
        }
        if (times.isEmpty()) return List.of();
        int bytes =
                raw.substring(0, markerPositions.getFirst())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                        .length;
        for (int i = 0; i < times.size(); i++) {
            if (i > 0 && times.get(i) < times.get(i - 1)) return List.of();
            String value =
                    raw.substring(
                            contentPositions.get(i),
                            i + 1 < times.size() ? markerPositions.get(i + 1) : raw.length());
            int size = value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (size > 0)
                result.add(
                        Map.of(
                                "start",
                                times.get(i),
                                "byteStart",
                                bytes,
                                "byteEnd",
                                bytes + size - 1,
                                "value",
                                value));
            bytes += size;
        }
        return result;
    }
}
