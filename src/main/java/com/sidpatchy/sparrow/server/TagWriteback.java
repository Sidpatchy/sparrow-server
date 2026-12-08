package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

import io.javalin.http.Context;

import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * Explicit single-track write-back. A preview binds the operation to saved overrides and file
 * contents.
 */
final class TagWriteback {
    private static final Map<String, FieldKey> TAGS =
            Map.of(
                    "title",
                    FieldKey.TITLE,
                    "artist",
                    FieldKey.ARTIST,
                    "genre",
                    FieldKey.GENRE,
                    "disc",
                    FieldKey.DISC_NO,
                    "position",
                    FieldKey.TRACK);

    static boolean enabled(Connection c) throws SQLException {
        return !rows(
                        c,
                        "SELECT value FROM server_setting WHERE name='metadata.writeback' AND"
                                + " value='true'")
                .isEmpty();
    }

    static Map<String, Object> settings(Database db, Context ctx, boolean write)
            throws SQLException {
        if (!write)
            return db.read(c -> Map.of("metadataSettings", Map.of("writeback", enabled(c))));
        MetadataEditor.requirePost(ctx);
        String value = required(ctx, "writeback");
        if (!Set.of("true", "false").contains(value))
            throw new ApiError(10, "Expected true or false");
        return db.write(c -> {
            update(
                    c,
                    """
                    INSERT INTO server_setting(name,value) VALUES('metadata.writeback',?)
                    ON CONFLICT(name) DO UPDATE SET value=excluded.value
                    """,
                    value);
            return Map.of("metadataSettings", Map.of("writeback", enabled(c)));
        });
    }

    private record Preview(
            String id,
            Path path,
            String hash,
            String audioHash,
            Map<String, String> fields,
            Map<String, String> before,
            String token) {
        Map<String, Object> response() {
            return Map.of(
                    "tagPreview",
                    Map.of(
                            "path",
                            path.toString(),
                            "fields",
                            fields,
                            "before",
                            before,
                            "token",
                            token));
        }
    }

    private static String hash(Path path) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = new DigestInputStream(Files.newInputStream(path), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Preview preview(Connection c, String id) throws SQLException {
        if (!enabled(c)) throw new ApiError(50, "File write-back is disabled");
        var row =
                one(
                        c,
                        "SELECT path,sha256,audio_hash,suffix FROM track WHERE id=? AND"
                                + " available=1",
                        id);
        if (!Set.of("flac", "mp3").contains(row.get("suffix")))
            throw new ApiError(10, "File write-back currently supports FLAC and MP3");
        var fields = new TreeMap<String, String>();
        for (var override :
                rows(
                        c,
                        "SELECT field,value FROM metadata_override WHERE scope='track' AND"
                                + " entity_id=?",
                        id)) {
            String field = (String) override.get("field");
            if (TAGS.containsKey(field)) fields.put(field, (String) override.get("value"));
        }
        if (fields.isEmpty()) throw new ApiError(10, "Save track overrides before writing tags");
        Path path = Path.of((String) row.get("path"));
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !path.equals(path.toRealPath()))
                throw new ApiError(10, "The indexed file is no longer at its original location");
            String hash = hash(path);
            if (!hash.equals(row.get("sha256")) || row.get("audio_hash") == null)
                throw new ApiError(10, "File has changed; scan the library before writing tags");
            var tag = AudioFileIO.read(path.toFile()).getTag();
            var before = new TreeMap<String, String>();
            for (String field : fields.keySet())
                before.put(field, tag == null ? "" : String.join("; ", tag.getAll(TAGS.get(field))));
            String token =
                    HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(
                                                    PlexImport.json(
                                                                    List.of(
                                                                            id,
                                                                            path.toString(),
                                                                            hash,
                                                                            fields))
                                                            .getBytes(
                                                                    java.nio.charset
                                                                            .StandardCharsets
                                                                            .UTF_8)));
            return new Preview(
                    id, path, hash, (String) row.get("audio_hash"), fields, before, token);
        } catch (ApiError e) {
            throw e;
        } catch (Exception e) {
            throw new ApiError(10, "Unable to read the indexed file");
        }
    }

    static Map<String, Object> handle(Database db, Context ctx, boolean write, LibraryScan scanner)
            throws SQLException {
        String id = required(ctx, "id");
        if (!write) return db.read(c -> preview(c, id).response());
        MetadataEditor.requirePost(ctx);
        String token = required(ctx, "token");
        synchronized (scanner) {
            if (Boolean.TRUE.equals(scanner.status().get("scanning")))
                throw new ApiError(10, "Wait for the library scan to finish");
            return db.write(c -> {
                Preview preview = preview(c, id);
                if (!preview.token().equals(token))
                    throw new ApiError(10, "Preview is out of date; preview the changes again");
                write(c, preview);
                return Map.of();
            });
        }
    }

    private static void write(Connection c, Preview preview) throws SQLException {
        Path path = preview.path();
        Path staged = null;
        try {
            // Edit a sibling copy, then replace atomically only after confirming the audio is
            // unchanged.
            staged =
                    Files.createTempFile(
                            path.getParent(),
                            ".sparrow-tags-",
                            path.getFileName()
                                    .toString()
                                    .substring(path.getFileName().toString().lastIndexOf('.')));
            Files.copy(
                    path,
                    staged,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.COPY_ATTRIBUTES);
            var audio = AudioFileIO.read(staged.toFile());
            var tag = audio.getTagOrCreateAndSetDefault();
            for (var field : preview.fields().entrySet())
                tag.setField(TAGS.get(field.getKey()), field.getValue());
            audio.commit();
            var verified = AudioFileIO.read(staged.toFile()).getTag();
            for (var field : preview.fields().entrySet())
                if (!field.getValue().equals(verified.getFirst(TAGS.get(field.getKey()))))
                    throw new IOException("Tag did not round-trip");
            if (!preview.audioHash().equals(Audio.analyze(staged).hash()))
                throw new IOException("Audio identity changed during tag edit");
            if (!preview.hash().equals(hash(path))) throw new IOException("Original file changed");
            String newHash = hash(staged);
            long bytes = Files.size(staged);
            Files.move(
                    staged,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            update(c, "UPDATE track SET sha256=?,bytes=? WHERE id=?", newHash, bytes, preview.id());
            for (var field : preview.fields().entrySet()) {
                String column = field.getKey();
                Object value =
                        Set.of("disc", "position").contains(column)
                                ? Integer.valueOf(field.getValue())
                                : field.getValue();
                update(c, "UPDATE track SET " + column + "=? WHERE id=?", value, preview.id());
            }
            MetadataEditor.changed(c);
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiError(10, "Could not safely write tags: " + e.getMessage());
        } finally {
            if (staged != null)
                try {
                    Files.deleteIfExists(staged);
                } catch (IOException ignored) {
                }
        }
    }
}
