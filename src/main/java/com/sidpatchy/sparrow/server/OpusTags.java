package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.Locale;
import java.util.List;
import java.util.TreeMap;

/** jaudiotagger does not have an Opus reader. FFprobe reads its Vorbis comments. */
record OpusTags(JsonNode stream, JsonNode format, TreeMap<String, String> tags) {
    static OpusTags read(Path path) throws Exception {
        BackgroundWork.checkpoint();
        var process = BackgroundWork.audioTool(List.of("ffprobe", "-v", "error", "-protocol_whitelist", "file,pipe",
                "-select_streams", "a:0", "-show_streams", "-show_format", "-of", "json", path.toString()))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var data = Responses.JSON.readTree(Audio.output(process));
        var stream = data.path("streams").required(0);
        var format = data.path("format");
        var tags = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        for (var section : new JsonNode[] {format, stream})
            section.path("tags").properties().forEach(e -> tags.put(e.getKey(), e.getValue().asText()));
        return new OpusTags(stream, format, tags);
    }

    String text(String name) {
        String value = tags.get(name);
        return value == null || value.isBlank() ? null : value.strip();
    }

    static boolean supports(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".opus");
    }
}
