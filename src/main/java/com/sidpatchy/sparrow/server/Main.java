package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.Map;

public final class Main {
    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        String command = args.length == 0 ? "serve" : args[0];
        Path database = Path.of(env.getOrDefault("SPARROW_DB", "data/sparrow.sqlite"));
        String pg = env.get("SPARROW_POSTGRES_URL");
        if (command.equals("backup")) {
            if (args.length != 2) throw new IllegalArgumentException("backup NEW_DATABASE_FILE");
            if (pg == null) Database.copySnapshot(database, Path.of(args[1]));
            else new Database(pg).exportSnapshot(Path.of(args[1]));
            return;
        }
        if (command.equals("restore")) {
            if (pg != null && args.length == 2) new Database(pg).importSnapshot(Path.of(args[1]));
            else if (args.length == 3) Database.copySnapshot(Path.of(args[1]), Path.of(args[2]));
            else
                throw new IllegalArgumentException(
                        "restore BACKUP NEW_DATABASE_FILE (or restore BACKUP for configured"
                                + " PostgreSQL)");
            return;
        }
        if (command.equals("verify")) {
            if (args.length != 2) throw new IllegalArgumentException("verify DATABASE_FILE");
            Database.verify(Path.of(args[1]));
            return;
        }
        var db = pg == null ? new Database(database) : new Database(pg);
        switch (command) {
            case "oidc-link" -> {
                if (args.length != 3)
                    throw new IllegalArgumentException("oidc-link SUBJECT USERNAME");
                var oidc = OidcSettings.configured(db);
                if (oidc == null)
                    throw new IllegalArgumentException(
                            "Configure the Authentik OIDC provider first");
                OidcService.link(db, oidc.issuer(), args[1], args[2]);
                System.out.println("Linked OIDC subject to " + args[2]);
            }
            case "revoke-oidc-credentials" -> {
                if (args.length < 2 || args.length > 3)
                    throw new IllegalArgumentException("revoke-oidc-credentials USERNAME [LABEL]");
                int count =
                        db.write(c ->
                                args.length == 3
                                        ? Database.update(
                                                c,
                                                "DELETE FROM oidc_credential WHERE username=? AND"
                                                        + " label=?",
                                                args[1],
                                                args[2])
                                        : Database.update(
                                                c,
                                                "DELETE FROM oidc_credential WHERE username=?",
                                                args[1]));
                System.out.println("Revoked " + count + " device credentials");
            }
            case "api-key" -> {
                if (args.length != 3) throw new IllegalArgumentException("api-key USERNAME LABEL");
                System.out.println(Accounts.createKey(db, args[1], args[2]));
            }
            case "revoke-api-key" -> {
                if (args.length != 3)
                    throw new IllegalArgumentException("revoke-api-key USERNAME LABEL");
                db.write(c -> {
                    Database.update(
                            c,
                            "DELETE FROM api_key WHERE username=? AND label=?",
                            args[1],
                            args[2]);
                    return null;
                });
            }
            case "plex-accounts" -> {
                if (args.length != 3)
                    throw new IllegalArgumentException("plex-accounts PLEX_SNAPSHOT SOURCE");
                var inventory = PlexImport.inventory(db, Path.of(args[1]), args[2]);
                System.out.println(
                        Responses.JSON
                                .writerWithDefaultPrettyPrinter()
                                .writeValueAsString(inventory));
            }
            case "plex-export-snapshot" -> {
                if (args.length != 3)
                    throw new IllegalArgumentException("plex-export-snapshot CHECKSUM NEW_FILE");
                PlexAdmin.exportArchive(db, args[1], Path.of(args[2]));
            }
            case "plex-import", "plex-media" -> {
                String usage =
                        command
                                + " PLEX_SNAPSHOT MAPPING.json [--dry-run]"
                                + (command.equals("plex-import") ? " [--allow-unprovisioned]" : "");
                if (args.length < 3 || args.length > 5) throw new IllegalArgumentException(usage);
                var options = new java.util.HashSet<String>();
                for (int i = 3; i < args.length; i++) {
                    if ((!args[i].equals("--dry-run")
                                    && !(command.equals("plex-import")
                                            && args[i].equals("--allow-unprovisioned")))
                            || !options.add(args[i])) throw new IllegalArgumentException(usage);
                }
                boolean dryRun = options.contains("--dry-run");
                PlexImport.Mapping mapping =
                        Responses.JSON
                                .readerFor(PlexImport.Mapping.class)
                                .with(
                                        com.fasterxml.jackson.core.JsonParser.Feature
                                                .STRICT_DUPLICATE_DETECTION)
                                .readValue(Path.of(args[2]).toFile());
                var importer = new PlexImport(mapping);
                var report =
                        command.equals("plex-media")
                                ? importer.media(db, Path.of(args[1]), dryRun)
                                : importer.run(
                                        db,
                                        Path.of(args[1]),
                                        dryRun,
                                        options.contains("--allow-unprovisioned"));
                System.out.println(
                        Responses.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            }
            case "serve" -> {
                String credentials = env.get("SPARROW_USERS");
                Map<String, String> users =
                        credentials == null
                                ? Map.of()
                                : Responses.JSON.readValue(credentials, new TypeReference<>() {});
                var server =
                        new Server(db, users)
                                .start(
                                        env.getOrDefault("SPARROW_HOST", "127.0.0.1"),
                                        Integer.parseInt(env.getOrDefault("SPARROW_PORT", "4040")));
                Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
            }
            case "import", "identify" -> {
                if (args.length < 2 || args.length > 3)
                    throw new IllegalArgumentException("import EDITION_DIRECTORY [LABEL]");
                String id =
                        EditionImporter.scan(
                                db,
                                Path.of(args[1]),
                                args.length == 3 ? args[2] : null,
                                null,
                                command.equals("identify"));
                System.out.println(id);
            }
            case "enrich" -> {
                if (args.length != 1
                        && (args.length != 3
                                || !java.util.List.of("artist", "edition").contains(args[1])))
                    throw new IllegalArgumentException("enrich [artist|edition ID]");
                new OnlineMetadata(db)
                        .refresh(
                                args.length == 3 ? args[1] : null,
                                args.length == 3 ? args[2] : null);
            }
            case "display-year" -> {
                if (args.length != 3)
                    throw new IllegalArgumentException("display-year GROUP_ID YEAR|auto");
                Integer year = args[2].equals("auto") ? null : Integer.valueOf(args[2]);
                if (year != null && (year < 1 || year > 9999))
                    throw new IllegalArgumentException("Invalid year");
                db.write(c -> {
                    if (Database.update(
                                    c,
                                    "UPDATE album_group SET display_year=? WHERE id=?",
                                    year,
                                    args[1])
                            == 0) {
                        throw new Database.Missing("Album group not found");
                    }
                    return null;
                });
            }
            case "relocate" -> {
                if (args.length != 3)
                    throw new IllegalArgumentException("relocate EDITION_ID NEW_DIRECTORY");
                System.out.println(EditionImporter.scan(db, Path.of(args[2]), null, args[1]));
            }
            default ->
                    throw new IllegalArgumentException(
                            "Commands: serve, import, identify, enrich, relocate, display-year,"
                                    + " backup, verify, restore, plex-accounts, plex-import,"
                                    + " plex-media, oidc-link, api-key, revoke-api-key,"
                                    + " revoke-oidc-credentials");
        }
    }
}
