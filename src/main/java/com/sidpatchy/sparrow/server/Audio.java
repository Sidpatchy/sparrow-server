package com.sidpatchy.sparrow.server;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Version 1: native-rate, native-channel-order signed 32-bit little-endian PCM. */
record Audio(String hash, String features) {
    static Audio analyze(Path file) throws Exception {
        return analyze(file, true);
    }

    static Audio analyzeForImport(Path file) throws Exception {
        return analyze(file, false);
    }

    private static Audio analyze(Path file, boolean strict) throws Exception {
        BackgroundWork.checkpoint();
        var probe = BackgroundWork.audioTool(List.of("ffprobe", "-v", "error", "-protocol_whitelist", "file,pipe",
                "-select_streams", "a:0", "-show_entries", "stream=sample_rate,channels,channel_layout",
                "-of", "json", file.toString())).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var info = Responses.JSON.readTree(output(probe)).path("streams").required(0);
        int rate = info.path("sample_rate").asInt();
        int channels = info.path("channels").asInt();
        if (rate <= 0 || channels <= 0) throw new IOException("Invalid audio stream: " + file);
        String layout = info.path("channel_layout").asText(switch (channels) {
            case 1 -> "mono";
            case 2 -> "stereo";
            default -> "unspecified";
        });
        var hash = MessageDigest.getInstance("SHA-256");
        hash.update(("pcm-v1:" + rate + ":" + channels + ":" + layout + "\n").getBytes(StandardCharsets.UTF_8));
        // Low-pass filters measure energy at several frequency bands on the first channel.
        double[] cutoffs = {100, 400, 1600, 6400};
        double[] gains = Arrays.stream(cutoffs).map(f -> 1 - Math.exp(-2 * Math.PI * f / rate)).toArray();
        double[] filter = new double[4], energy = new double[5];
        long frames = 0;
        BackgroundWork.checkpoint();
        var process = ffmpegBuilder(file, strict, "-c:a", "pcm_s32le", "-f", "s32le", "pipe:1").start();
        var diagnostic = new java.io.ByteArrayOutputStream();
        Thread stderr = Thread.startVirtualThread(() -> {
            try (var input = process.getErrorStream()) {
                byte[] buffer = new byte[4096];
                int size;
                while ((size = input.read(buffer)) != -1) {
                    int remaining = 8192 - diagnostic.size();
                    if (remaining > 0) diagnostic.write(buffer, 0, Math.min(size, remaining));
                }
            } catch (IOException ignored) {}
        });
        try (var in = process.getInputStream()) {
            byte[] block = new byte[4096 * 4 * channels];
            int size;
            while ((size = in.readNBytes(block, 0, block.length)) > 0) {
                BackgroundWork.checkpoint();
                if (size % (4 * channels) != 0) throw new IOException("Incomplete PCM frame");
                hash.update(block, 0, size);
                var samples = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < size; i += channels * 4) {
                    double sample = samples.getInt(i) / 2147483648d;
                    double lower = 0;
                    for (int b = 0; b < filter.length; b++) {
                        filter[b] += gains[b] * (sample - filter[b]);
                        double band = filter[b] - lower;
                        energy[b] += band * band;
                        lower = filter[b];
                    }
                    energy[4] += (sample - lower) * (sample - lower);
                    frames++;
                }
            }
            int exit = process.waitFor();
            stderr.join();
            if (exit != 0 || frames == 0)
                throw new IOException("Cannot decode " + file + ": "
                        + diagnostic.toString(StandardCharsets.UTF_8).strip());
            // Recovered audio can play, but partial PCM is not a recording identity.
            if (!strict && diagnostic.size() != 0) return new Audio(null, null);
        } finally {
            process.destroyForcibly();
        }
        double total = Arrays.stream(energy).sum();
        double[] features = new double[6];
        for (int b = 0; b < energy.length; b++) features[b] = Math.sqrt(energy[b] / Math.max(total, 1e-20));
        features[5] = Math.sqrt(total / frames);
        return new Audio("pcm-v1:" + HexFormat.of().formatHex(hash.digest()), Responses.JSON.writeValueAsString(features));
    }

    static Process ffmpeg(Path path, String... output) throws IOException {
        return ffmpegBuilder(path, true, output).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    static Process ffmpegForPlayback(Path path, String... output) throws IOException {
        return ffmpegBuilder(path, false, output).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static ProcessBuilder ffmpegBuilder(Path path, boolean strict, String... output) {
        var args = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-v", "error"));
        if (strict) args.add("-xerror");
        args.addAll(List.of("-protocol_whitelist",
                "file,pipe", "-i", path.toString(), "-map", "0:a:0", "-map_metadata", "-1"));
        args.addAll(List.of(output));
        return BackgroundWork.audioTool(args);
    }

    static String output(Process process) throws IOException, InterruptedException {
        try (var input = process.getInputStream()) {
            String text = new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
            if (process.waitFor() != 0) throw new IOException("Audio tool exited unsuccessfully");
            return text;
        } finally {
            process.destroyForcibly();
        }
    }
}
