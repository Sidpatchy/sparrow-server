package com.sidpatchy.sparrow.server;

import org.jaudiotagger.audio.AudioFileIO;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import javax.imageio.ImageIO;

record CoverArt(String mime, byte[] bytes) {
    private static final int LIMIT = 32 * 1024 * 1024;

    String revision() {
        try {
            return java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static CoverArt artist(Path directory) throws IOException {
        if (directory == null) return null;
        for (String extension : List.of(".jpg", ".png", ".jpeg")) {
            Path path = directory.resolve("artist" + extension);
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= LIMIT) {
                CoverArt art = identify(Files.readAllBytes(path));
                if (art != null) return art;
            }
        }
        return null;
    }

    static CoverArt find(Path directory, List<EditionImporter.Song> songs) throws Exception {
        if (songs.isEmpty()) return null;
        for (String stem : List.of("cover", "folder", "front")) {
            for (String extension : List.of(".jpg", ".png", ".jpeg")) {
                Path path = directory.resolve(stem + extension);
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.size(path) <= LIMIT) {
                    var art = identify(Files.readAllBytes(path));
                    if (art != null) return art;
                }
            }
        }
        for (var song : songs) {
            if (OpusTags.supports(song.path())) continue;
            var tag = AudioFileIO.read(song.path().toFile()).getTag();
            if (tag != null && tag.getFirstArtwork() != null) {
                var art = identify(tag.getFirstArtwork().getBinaryData());
                if (art != null) return art;
            }
        }
        return null;
    }

    static CoverArt identify(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > LIMIT) return null;
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                return switch (format) {
                    case "png", "jpeg", "gif" -> new CoverArt("image/" + format, bytes);
                    default -> null;
                };
            } finally {
                reader.dispose();
            }
        }
    }

    CoverArt thumbnail(int limit) throws IOException {
        return thumbnail(limit, false);
    }

    CoverArt thumbnail(int limit, boolean compact) throws IOException {
        if (limit == 0) return this;
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var reader = ImageIO.getImageReaders(input).next();
            try {
                reader.setInput(input);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                int longest = Math.max(w, h);
                if (longest <= limit) return this;
                var params = reader.getDefaultReadParam();
                int sample = Math.max(1, longest / limit);
                params.setSourceSubsampling(sample, sample, 0, 0);
                var source = reader.read(0, params);
                boolean opaque = compact && !source.getColorModel().hasAlpha();
                var scaled =
                        new BufferedImage(
                                Math.max(1, (int) ((long) w * limit / longest)),
                                Math.max(1, (int) ((long) h * limit / longest)),
                                opaque ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
                var graphics = scaled.createGraphics();
                try {
                    graphics.setRenderingHint(
                            RenderingHints.KEY_INTERPOLATION,
                            RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    graphics.drawImage(source, 0, 0, scaled.getWidth(), scaled.getHeight(), null);
                } finally {
                    graphics.dispose();
                }
                var out = new ByteArrayOutputStream();
                if (compact && !opaque) {
                    opaque = true;
                    for (int y = 0; y < scaled.getHeight() && opaque; y++)
                        for (int x = 0; x < scaled.getWidth(); x++)
                            if ((scaled.getRGB(x, y) >>> 24) != 255) {
                                opaque = false;
                                break;
                            }
                }
                if (opaque) {
                    if (scaled.getType() != BufferedImage.TYPE_INT_RGB) {
                        var rgb = new BufferedImage(scaled.getWidth(), scaled.getHeight(),
                                BufferedImage.TYPE_INT_RGB);
                        var draw = rgb.createGraphics();
                        try {
                            draw.drawImage(scaled, 0, 0, null);
                        } finally {
                            draw.dispose();
                        }
                        scaled = rgb;
                    }
                    var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
                    try (var output = ImageIO.createImageOutputStream(out)) {
                        writer.setOutput(output);
                        var options = writer.getDefaultWriteParam();
                        options.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                        options.setCompressionQuality(.85f);
                        writer.write(null, new javax.imageio.IIOImage(scaled, null, null), options);
                    } finally {
                        writer.dispose();
                    }
                    return new CoverArt("image/jpeg", out.toByteArray());
                }
                ImageIO.write(scaled, "png", out);
                return new CoverArt("image/png", out.toByteArray());
            } finally {
                reader.dispose();
            }
        }
    }
}
