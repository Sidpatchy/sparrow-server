package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.javalin.http.Context;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

final class Transcoding {
    private record Plan(
            String user,
            String track,
            String type,
            String hash,
            String codec,
            String container,
            int channels,
            int rate,
            int bitrate,
            long expires) {}

    private final Database db;
    private final Map<String, Plan> plans = new ConcurrentHashMap<>();
    private final Podcasts podcasts;
    private final TransferGovernor transfers;

    Transcoding(Database db, Podcasts podcasts, TransferGovernor transfers) {
        this.db = db;
        this.podcasts = podcasts;
        this.transfers = transfers;
    }

    Map<String, ?> decide(Context ctx, String user) throws Exception {
        if (!ctx.method().toString().equals("POST"))
            throw new ApiError(0, "POST with ClientInfo JSON is required");
        String id = required(ctx, "mediaId");
        String type = required(ctx, "mediaType");
        if (!List.of("song", "podcast").contains(type)) throw new ApiError(10, "Invalid mediaType");
        JsonNode client;
        try {
            client = Responses.JSON.readTree(ctx.body());
        } catch (java.io.IOException e) {
            throw new ApiError(10, "Invalid ClientInfo JSON");
        }
        if (client == null
                || !client.isObject()
                || !client.path("name").isTextual()
                || !client.path("platform").isTextual())
            throw new ApiError(10, "ClientInfo name and platform are required");
        var track = track(id, type);
        Path path = checked(track);
        var proc =
                new ProcessBuilder(
                                "ffprobe",
                                "-v",
                                "error",
                                "-protocol_whitelist",
                                "file,pipe",
                                "-select_streams",
                                "a:0",
                                "-show_streams",
                                "-show_format",
                                "-of",
                                "json",
                                path.toString())
                        .start();
        var probe = Responses.JSON.readTree(Audio.output(proc));
        JsonNode stream = probe.path("streams").required(0);
        String codec = stream.path("codec_name").asText(), container = (String) track.get("suffix");
        if (container.equals("m4a")) container = "mp4";
        if (container.equals("opus")) container = "ogg";
        int channels = stream.path("channels").asInt(),
                rate = stream.path("sample_rate").asInt(),
                bitrate = probe.path("format").path("bit_rate").asInt();
        if (bitrate == 0) bitrate = stream.path("bit_rate").asInt();
        var source = details(container, codec, channels, rate, bitrate);
        int depth =
                stream.path("bits_per_raw_sample").asInt(stream.path("bits_per_sample").asInt());
        if (depth > 0) source.put("audioBitdepth", depth);
        if (stream.path("profile").isTextual())
            source.put("audioProfile", stream.path("profile").asText());
        int cap =
                db.read(c -> ((Number) Accounts.account(c, user).get("max_bitrate")).intValue())
                        * 1000;
        int maximum = bound(client.path("maxAudioBitrate").asInt(), cap);
        var reasons = new ArrayList<String>();
        boolean direct = false;
        for (var profile : client.path("directPlayProfiles")) {
            String reason = "";
            if (!accepts(profile.path("containers"), container)
                    || !accepts(profile.path("audioCodecs"), codec)
                    || !accepts(profile.path("protocols"), "http"))
                reason = "ContainerCodecOrProtocolNotSupported";
            else if (profile.path("maxAudioChannels").asInt() > 0
                    && channels > profile.path("maxAudioChannels").asInt())
                reason = "AudioChannelsNotSupported";
            else if (maximum > 0 && (bitrate <= 0 || bitrate > maximum))
                reason = "AudioBitrateTooHigh";
            else if (!limits(client, codec, source)) reason = "CodecLimitations";
            if (reason.isEmpty()) direct = true;
            reasons.add(reason);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("canDirectPlay", direct);
        result.put("canTranscode", false);
        result.put("sourceStream", source);
        if (!direct) result.put("transcodeReason", reasons);
        if (direct) return Map.of("transcodeDecision", result);
        for (var profile : client.path("transcodingProfiles")) {
            String target = profile.path("audioCodec").asText(),
                    format = profile.path("container").asText();
            if (!profile.path("protocol").asText().equals("http") || !supported(target, format))
                continue;
            int ch =
                    Math.max(
                            1,
                            Math.min(
                                    Math.min(channels, 2),
                                    profile.path("maxAudioChannels").asInt(2)));
            int hz = target.equals("opus") ? 48000 : 44100;
            int b = bound(maximum, client.path("maxTranscodingAudioBitrate").asInt());
            b = Math.min(b == 0 ? 192000 : b, 320000);
            if (target.equals("flac")
                    && b > 0
                    && (maximum > 0 || client.path("maxTranscodingAudioBitrate").asInt() > 0))
                continue;
            var destination = details(format, target, ch, hz, target.equals("flac") ? 0 : b);
            if (!limits(client, target, destination)) continue;
            long now = System.currentTimeMillis();
            plans.entrySet().removeIf(e -> e.getValue().expires < now);
            if (plans.size() >= 10000) throw new ApiError(0, "Too many active transcode decisions");
            String token = UUID.randomUUID().toString();
            plans.put(
                    token,
                    new Plan(
                            user,
                            id,
                            type,
                            (String) track.get("sha256"),
                            target,
                            format,
                            ch,
                            hz,
                            b,
                            now + 86_400_000L));
            result.put("canTranscode", true);
            result.put("transcodeParams", token);
            result.put("transcodeStream", destination);
            return Map.of("transcodeDecision", result);
        }
        result.put("errorReason", "No supported HTTP transcoding profile satisfies client limits");
        return Map.of("transcodeDecision", result);
    }

    private static boolean supported(String codec, String format) {
        return switch (codec) {
            case "mp3", "flac" -> format.equals(codec);
            case "opus" -> format.equals("ogg") || format.equals("opus");
            case "aac" -> format.equals("mp4") || format.equals("aac");
            default -> false;
        };
    }

    private static int bound(int a, int b) {
        return a <= 0 ? Math.max(b, 0) : b <= 0 ? a : Math.min(a, b);
    }

    private static boolean accepts(JsonNode array, String value) {
        if (array.isEmpty()) return true;
        for (var item : array) if (item.asText().equalsIgnoreCase(value)) return true;
        return false;
    }

    private static Map<String, Object> details(
            String container, String codec, int channels, int rate, int bitrate) {
        var result = new LinkedHashMap<String, Object>();
        result.put("protocol", "http");
        result.put("container", container);
        result.put("codec", codec);
        if (channels > 0) result.put("audioChannels", channels);
        if (rate > 0) result.put("audioSamplerate", rate);
        if (bitrate > 0) result.put("audioBitrate", bitrate);
        return result;
    }

    private static boolean limits(JsonNode client, String codec, Map<String, Object> info) {
        for (var profile : client.path("codecProfiles"))
            if (profile.path("type").asText().equals("AudioCodec")
                    && profile.path("name").asText().equalsIgnoreCase(codec)) {
                for (var limit : profile.path("limitations")) {
                    Object actual = info.get(limit.path("name").asText());
                    if (actual == null) {
                        if (limit.path("required").asBoolean()) return false;
                        continue;
                    }
                    var values = limit.path("values");
                    boolean equal = false;
                    for (var v : values)
                        if (v.asText().equalsIgnoreCase(actual.toString())) equal = true;
                    String cmp = limit.path("comparison").asText();
                    boolean allowed =
                            switch (cmp) {
                                case "Equals" -> equal;
                                case "NotEquals" -> !equal;
                                case "LessThanEqual", "GreaterThanEqual" -> {
                                    if (!(actual instanceof Number n)
                                            || !values.isArray()
                                            || values.isEmpty()) yield false;
                                    double compare = values.get(0).asDouble(Double.NaN);
                                    yield cmp.equals("LessThanEqual")
                                            ? n.doubleValue() <= compare
                                            : n.doubleValue() >= compare;
                                }
                                default -> false;
                            };
                    if (!allowed && limit.path("required").asBoolean()) return false;
                }
            }
        return true;
    }

    private Map<String, Object> track(String id, String type) throws java.sql.SQLException {
        return db.read(c ->
                type.equals("podcast")
                        ? podcasts.media(c, id)
                        : one(
                                c,
                                "SELECT path,bytes,suffix,sha256 FROM track WHERE id=? AND"
                                    + " available=1",
                                id));
    }

    private static Path checked(Map<String, Object> track) throws java.io.IOException {
        Path path = Path.of((String) track.get("path"));
        if (!Files.isRegularFile(path)
                || !path.equals(path.toRealPath())
                || Files.size(path) != ((Number) track.get("bytes")).longValue())
            throw new Missing("Track unavailable");
        return path;
    }

    void stream(Context ctx, String user) throws Exception {
        String type = required(ctx, "mediaType");
        if (!List.of("song", "podcast").contains(type)) throw new ApiError(10, "Invalid mediaType");
        String id = required(ctx, "mediaId");
        Plan plan = plans.get(required(ctx, "transcodeParams"));
        if (plan == null
                || !plan.user.equals(user)
                || !plan.track.equals(id)
                || !plan.type.equals(type)
                || plan.expires < System.currentTimeMillis())
            throw new Missing("Transcode decision expired or invalid");
        var track = track(id, type);
        if (!plan.hash.equals(track.get("sha256")))
            throw new Missing("Track changed; request a new transcode decision");
        long offset = position(ctx, "offset", 0L);
        int cap =
                db.read(c -> ((Number) Accounts.account(c, user).get("max_bitrate")).intValue())
                        * 1000;
        if (cap > 0 && (plan.codec.equals("flac") || plan.bitrate > cap))
            throw new ApiError(50, "Bitrate restriction changed; request a new decision");
        String encoder =
                switch (plan.codec) {
                    case "mp3" -> "libmp3lame";
                    case "opus" -> "libopus";
                    default -> plan.codec;
                };
        var options =
                new ArrayList<>(
                        List.of(
                                "-c:a",
                                encoder,
                                "-ac",
                                Integer.toString(plan.channels),
                                "-ar",
                                Integer.toString(plan.rate),
                                "-ss",
                                Long.toString(offset)));
        if (!plan.codec.equals("flac"))
            options.addAll(List.of("-b:a", Integer.toString(plan.bitrate)));
        String mux = plan.container;
        if (mux.equals("mp4")) options.addAll(List.of("-movflags", "frag_keyframe+empty_moov"));
        if (mux.equals("aac")) mux = "adts";
        options.addAll(List.of("-f", mux, "pipe:1"));
        String mime = plan.container.equals("mp4") ? "audio/mp4" : Catalog.mime(plan.container);
        pipe(ctx, checked(track), mime, options, db.background, transfers);
    }

    static void pipe(Context ctx, Path path, String mime, List<String> options, BackgroundWork priority,
                     TransferGovernor transfers)
            throws java.io.IOException {
        var process = Audio.ffmpegForPlayback(path, options.toArray(String[]::new));
        var stream = new java.io.FilterInputStream(process.getInputStream()) {
                            @Override
                            public void close() throws java.io.IOException {
                                try {
                                    super.close();
                                } finally {
                                    process.destroyForcibly();
                                }
                            }
                        };
        ctx.contentType(mime).result(transfers.playback(priority.prioritize(stream)));
    }
}
