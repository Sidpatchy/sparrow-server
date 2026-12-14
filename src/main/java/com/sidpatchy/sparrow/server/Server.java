package com.sidpatchy.sparrow.server;

import static com.sidpatchy.sparrow.server.Database.*;

import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;

import org.eclipse.jetty.http.QuotedQualityCSV;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Year;
import java.time.ZoneOffset;
import java.util.*;

final class Server {
    private final Database db;
    private final Accounts accounts;
    private final LibraryScan scanner;
    private final SonicBackfill sonicBackfill;
    private final Transcoding transcoding;
    private final DownloadEncodes downloadEncodes = new DownloadEncodes();
    private final TransferGovernor transfers;
    private final Hls hls;
    private final Jukebox jukebox;
    private final Podcasts podcasts;
    private final CatalogSearch search;
    private final ArtworkVariants artwork = new ArtworkVariants();
    private final MediaArtwork mediaArtwork = new MediaArtwork();
    private final PlexAdmin plexAdmin;
    private final OnlineLyrics lyrics;

    Server(Database db, Map<String, String> users) throws Exception {
        this(db, users, OidcSettings.configured(db));
    }

    Server(Database db, Map<String, String> users, OidcConfig oidc) throws Exception {
        this(db, users, oidc, TransferGovernor.configured(System.getenv()));
    }

    Server(Database db, Map<String, String> users, OidcConfig oidc, TransferGovernor transfers) throws Exception {
        this(db, users, oidc, transfers, new OnlineLyrics(db, System.getenv()));
    }

    Server(Database db, Map<String, String> users, OidcConfig oidc, TransferGovernor transfers, OnlineLyrics lyrics)
            throws Exception {
        this.db = db;
        this.lyrics = lyrics;
        this.transfers = transfers;
        this.search = new CatalogSearch(db);
        this.plexAdmin = new PlexAdmin(db);
        this.accounts = new Accounts(db, users, oidc);
        this.scanner = new LibraryScan(db);
        this.sonicBackfill = new SonicBackfill(db, scanner::isScanning);
        this.podcasts = new Podcasts(db);
        this.transcoding = new Transcoding(db, podcasts, transfers);
        this.hls = new Hls(db, podcasts, transfers);
        this.jukebox = new Jukebox(db);
    }

    Javalin start(String host, int port) {
        return start(host, port, TlsConfig.configured(System.getenv()));
    }

    Javalin start(String host, int port, TlsConfig tls) {
        boolean startupScan;
        try {
            startupScan = ScanSettings.get(db).scanOnStart();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot load scan settings", e);
        }
        Thread waveformBackfill =
                Thread.startVirtualThread(() -> db.background.run(() -> {
                    if (startupScan) return;
                    try {
                        Waveforms.backfill(db, null);
                    } catch (SQLException e) {
                        LoggerFactory.getLogger(Server.class).warn("Waveform backfill failed", e);
                    }
                }));
        Thread diagnosticRetention = Thread.startVirtualThread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        PlayerDiagnostics.prune(db);
                    } catch (SQLException e) {
                        LoggerFactory.getLogger(Server.class).warn("Unable to prune player diagnostics");
                    }
                    Thread.sleep(3_600_000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        var app = Javalin.create(
                        config -> {
                            if (tls != null) tls.configure(config.jetty, host, port);
                            String playerDirectory = System.getenv("SPARROW_PLAYER_DIR");
                            if (playerDirectory != null && !playerDirectory.isBlank()) {
                                config.routes.before("/", ctx -> {
                                    String method = ctx.req().getMethod();
                                    if (!method.equals("GET") && !method.equals("HEAD")) return;
                                    ctx.addHeader("Vary", "Accept");
                                    var accept = new QuotedQualityCSV();
                                    ctx.req().getHeaders("Accept").asIterator().forEachRemaining(accept::addValue);
                                    if (accept.getValues().stream()
                                            .anyMatch(type -> type.split(";", 2)[0].trim().equalsIgnoreCase("text/html"))) {
                                        redirectToPlayer(ctx, HttpStatus.FOUND);
                                    }
                                });
                                // The shell and its offline worker resolve assets relative to /player/.
                                config.routes.before("/player", ctx -> {
                                    if ("/player".equals(ctx.path())) {
                                        redirectToPlayer(ctx, HttpStatus.PERMANENT_REDIRECT);
                                    }
                                });
                                config.staticFiles.add(files -> {
                                    files.hostedPath = "/player";
                                    files.directory =
                                            Path.of(playerDirectory).toAbsolutePath().toString();
                                    files.location = io.javalin.http.staticfiles.Location.EXTERNAL;
                                    files.headers = Map.of("Cache-Control", "no-cache");
                                });
                            }
                            config.events.serverStopped(search::close);
                            config.events.serverStopped(() -> BackgroundWork.stop(diagnosticRetention));
                            config.events.serverStopped(plexAdmin::close);
                             config.events.serverStopped(() -> BackgroundWork.stop(waveformBackfill));
                            config.events.serverStopped(downloadEncodes::close);
                            config.events.serverStopped(scanner::stop);
                            config.events.serverStopped(sonicBackfill::close);
                            config.events.serverStopped(hls::close);
                            config.events.serverStopped(jukebox::close);
                            config.routes.get(
                                    "/openapi.yaml",
                                    ctx -> {
                                        try (var input =
                                                Server.class.getResourceAsStream("/openapi.yaml")) {
                                            ctx.contentType("application/yaml")
                                                    .result(
                                                            Objects.requireNonNull(input)
                                                                    .readAllBytes());
                                        }
                                    });
                            config.routes.get("/rest/{method}", this::handle);
                            config.routes.post("/rest/{method}", this::handle);
                            config.routes.get(
                                     "/share/{share}", ctx -> Community.publicShare(db, ctx, false, transfers));
                            config.routes.get(
                                    "/share/{share}/{track}",
                                     ctx -> Community.publicShare(db, ctx, true, transfers));
                            config.routes.get("/rest/hls/{token}/{file}", hls::segment);
                            config.routes.get(
                                    "/rest/media-artwork/{token}", ctx -> mediaArtwork.serve(db, artwork, ctx));
                            config.routes.get("/auth/oidc/status", ctx -> oidcRoute(ctx, "status"));
                            config.routes.get("/auth/oidc/login", ctx -> oidcRoute(ctx, "login"));
                            config.routes.get(
                                    "/auth/oidc/callback", ctx -> oidcRoute(ctx, "callback"));
                            config.routes.post(
                                    "/auth/oidc/device", ctx -> oidcRoute(ctx, "device"));
                            config.routes.post(
                                    "/auth/oidc/device/token",
                                    ctx -> oidcRoute(ctx, "poll-device"));
                            config.routes.get("/auth/credentials", ctx -> oidcRoute(ctx, "list"));
                            config.routes.post(
                                    "/auth/credentials", ctx -> oidcRoute(ctx, "create"));
                            config.routes.delete(
                                    "/auth/credentials/{id}", ctx -> oidcRoute(ctx, "revoke"));
                        })
                .start(host, port);
        if (startupScan) {
            try {
                scanner.start();
            } catch (SQLException e) {
                LoggerFactory.getLogger(Server.class).warn("Unable to start library scan", e);
            }
        }
        search.start(db);
        try {
            sonicBackfill.start();
        } catch (SQLException e) {
            LoggerFactory.getLogger(Server.class).warn("Unable to start Sonic analysis", e);
        }
        return app;
    }

    private static void redirectToPlayer(Context ctx, HttpStatus status) {
        String query = ctx.queryString();
        ctx.redirect("/player/" + (query == null ? "" : "?" + query), status);
    }

    private void oidcRoute(Context ctx, String action) throws Exception {
        ctx.header("Cache-Control", "no-store")
                .header("Pragma", "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .header("X-Content-Type-Options", "nosniff");
        OidcService oidc = accounts.oidc();
        if (action.equals("status")) {
            ctx.json(oidc == null ? Map.of("enabled", false) : oidc.status());
            return;
        }
        if (oidc == null) {
            ctx.status(404).json(Map.of("error", "OIDC authentication is not configured"));
            return;
        }
        try {
            switch (action) {
                case "login" -> oidc.login(ctx);
                case "callback" -> ctx.json(oidc.callback(ctx));
                case "device" -> ctx.json(oidc.startDevice(ctx));
                case "poll-device" -> ctx.json(oidc.pollDevice(ctx));
                case "create" -> ctx.json(oidc.createFromBearer(ctx));
                case "list" -> ctx.json(oidc.credentials(accounts.authenticate(ctx)));
                case "revoke" -> {
                    oidc.revoke(accounts.authenticate(ctx), ctx.pathParam("id"));
                    ctx.status(204);
                }
                default -> throw new IllegalStateException("Unknown OIDC route");
            }
        } catch (ApiError e) {
            int status =
                    switch (e.code) {
                        case 40, 44 -> 401;
                        case 50 -> 403;
                        case 70 -> 404;
                        default -> 400;
                    };
            ctx.status(status).json(Map.of("error", e.getMessage()));
        } catch (Missing e) {
            ctx.status(404).json(Map.of("error", "Credential not found"));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LoggerFactory.getLogger(Server.class)
                    .warn("OIDC {} failed: {}", action, e.getClass().getSimpleName());
            ctx.status(action.equals("login") || action.equals("device") ? 502 : 401)
                    .json(Map.of("error", "Authentik authentication could not be completed"));
        }
    }

    private void handle(Context ctx) throws Exception {
        long started = System.nanoTime();
        String method = ctx.pathParam("method").replaceFirst("\\.view$", "");
        String format = param(ctx, "f");
        boolean hlsRequest = method.equals("hls") || method.equals("hls.m3u8");
        if (hlsRequest) format = "xml";
        boolean download = switch (method) {
            case "download", "downloadSparrowAudio", "cacheSparrowAudio" -> true;
            default -> false;
        };
        boolean foreground = !download && !method.equals("getSparrowTransferStatus");
        if (foreground) transfers.beginForeground();
        // Long-lived streams must not prevent maintenance for the entire song.
        boolean status = switch (method) {
            case "getScanStatus", "getSparrowScanReport", "getSparrowSonicAnalysisStatus" -> true;
            default -> false;
        };
        boolean interactive = !status && switch (method) {
            case "stream", "download", "downloadSparrowAudio", "cacheSparrowAudio", "getTranscodeStream", "hls", "hls.m3u8" -> false;
            default -> true;
        };
        if (interactive) db.background.beginInteractive();
        else if (!status) db.background.touch();
        try {
            if (method.equals("getOpenSubsonicExtensions")) {
                var extensions = new ArrayList<Map<String, Object>>();
                for (String name :
                        List.of(
                                "formPost",
                                "apiKeyAuthentication",
                                "transcodeOffset",
                                "transcoding",
                                "getPodcastEpisode",
                                "indexBasedQueue",
                                "playbackReport",
                                "topSongsByArtistId",
                                "sparrowEditions",
                                "sparrowAlbumGroupSummaries",
                                "sparrowAlbumGroupTracks",
                                "sparrowPlexArchive",
                                "sparrowPlexImport",
                                "sparrowPlexUpload",
                                "sparrowSetup",
                                "sonicSimilarity",
                                "sparrowGuestDJ",
                                "sparrowSonicManagement",
                                "sparrowTasteProfile",
                                "sparrowStatistics",
                                "sparrowListeningCharts",
                                "sparrowExperience",
                                "sparrowWaveforms",
                                "sparrowDownloadTranscoding",
                                "sparrowManagedDownloads",
                                "sparrowPlayerSettings",
                                "sparrowDiagnostics",
                                "sparrowMetadata",
                                "sparrowMetadataEditor",
                                "sparrowMediaArtwork",
                                "sparrowOnlineArtwork",
                                "sparrowArtworkSources",
                                "sparrowArtistMerge",
                                "sparrowManagement",
                                "sparrowScanReport",
                                "sparrowScanSettings",
                                "sparrowProviderSettings",
                                "sparrowPodcastStorage",
                                "sparrowOidcSettings",
                                "sparrowWebSession"))
                    extensions.add(Map.of("name", name, "versions", List.of(1)));
                extensions.add(Map.of("name", "songLyrics", "versions", List.of(1, 2)));
                if (db.read(EmbeddedSonic::enabled)) {
                    extensions.add(Map.of("name", "sparrowSonicDiscovery", "versions", List.of(1)));
                    extensions.add(Map.of("name", "sparrowCustomRadio", "versions", List.of(1)));
                    extensions.add(Map.of("name", "sparrowRadioPresets", "versions", List.of(1)));
                    extensions.add(Map.of("name", "sparrowPersonalMixes", "versions", List.of(1)));
                    extensions.add(Map.of("name", "sparrowSonicAnalysis", "versions", List.of(1)));
                }
                if (accounts.oidc() != null)
                    extensions.add(Map.of("name", "sparrowOidc", "versions", List.of(1)));
                Responses.send(ctx, format, Map.of("openSubsonicExtensions", extensions));
                return;
            }
            if (method.equals("getSparrowServerIdentity")) {
                Responses.send(
                        ctx,
                        format,
                        Map.of("serverIdentity", Map.of("id", PlayerPreferences.identity(db))));
                return;
            }
            if (method.equals("getSparrowSetup") || method.equals("completeSparrowSetup")) {
                ctx.header("Cache-Control", "no-store");
                validateVersion(ctx);
                if (method.equals("completeSparrowSetup")) accounts.setup(ctx);
                Responses.send(
                        ctx, format, Map.of("setup", Map.of("required", accounts.setupRequired())));
                return;
            }
            if (List.of("createSparrowSession", "getSparrowSession", "deleteSparrowSession")
                    .contains(method)) {
                validateVersion(ctx);
                Map<String, ?> session =
                        switch (method) {
                            case "createSparrowSession" ->
                                    Map.of(
                                            "session",
                                            Map.of("username", accounts.createBrowserSession(ctx)));
                            case "getSparrowSession" ->
                                    Map.of(
                                            "session",
                                            Map.of("username", accounts.browserUser(ctx)));
                            default -> {
                                accounts.endBrowserSession(ctx);
                                yield Map.of();
                            }
                        };
                Responses.send(ctx, format, session);
                return;
            }
            if (method.equals("tokenInfo")
                    && (param(ctx, "apiKey") == null || OidcService.accessToken(ctx) != null))
                throw new ApiError(44, "API key required");
            String user = accounts.authenticate(ctx);
            validateVersion(ctx);
            if (hlsRequest) {
                accounts.requireRole(user, "stream");
                hls.start(ctx, user);
                return;
            }
            if (param(ctx, "musicFolderId") != null
                    && !param(ctx, "musicFolderId").equals("1")
                    && !List.of("createUser", "updateUser").contains(method))
                throw new Missing("Music folder not found");
            if (method.equals("getTranscodeStream")) {
                accounts.requireRole(user, "stream");
                transcoding.stream(ctx, user);
                return;
            }
            if (method.equals("getAvatar")) {
                Community.avatar(db, ctx);
                return;
            }
            if (method.equals("getCoverArt")) {
                String id = required(ctx, "id");
                var variant = artwork.get(db, id, integer(ctx, "size", 0, 0, 2048));
                ctx.header("Cache-Control", "private, no-cache").header("ETag", variant.etag());
                if (variant.etag().equals(ctx.header("If-None-Match"))) ctx.status(304);
                else ctx.contentType(variant.art().mime()).result(variant.art().bytes());
                return;
            }
            if (download) {
                accounts.requireRole(user, "download");
                if (method.equals("cacheSparrowAudio")) accounts.requireRole(user, "stream");
                try (var transfer = transfers.admit()) {
                    download(ctx, method, user, transfer);
                }
                return;
            }
            if (method.equals("stream")) {
                accounts.requireRole(user, "stream");
                stream(ctx, user);
                return;
            }
            Map<String, ?> result =
                    switch (method) {
                        case "ping" -> Map.of();
                        case "createSparrowMediaArtwork" -> {
                            if (!ctx.method().name().equals("POST"))
                                throw new ApiError(10, "Use POST to request media artwork");
                            ctx.header("Cache-Control", "private, no-store");
                            yield Map.of("mediaArtwork", Map.of("token", mediaArtwork.issue(required(ctx, "id"))));
                        }
                        case "getSparrowTransferStatus" -> {
                            accounts.requireRole(user, "admin");
                            yield Map.of("transferStatus", transfers.status());
                        }
                        case "getTranscodeDecision" -> {
                            accounts.requireRole(user, "stream");
                            yield transcoding.decide(ctx, user);
                        }
                        case "tokenInfo" -> {
                            if (param(ctx, "apiKey") == null)
                                throw new ApiError(44, "API key required");
                            yield Map.of("tokenInfo", Map.of("username", user));
                        }
                        case "getLicense" -> Map.of("license", Map.of("valid", true));
                        case "jukeboxControl" -> jukebox.control(ctx, user);
                        case "getVideos" -> Map.of("videos", Map.of("video", List.of()));
                        case "getVideoInfo", "getCaptions" -> {
                            required(ctx, "id");
                            throw new Missing("No video with this ID in the audio library");
                        }
                        case "getPodcasts",
                                "getNewestPodcasts",
                                "getPodcastEpisode",
                                "createPodcastChannel",
                                "deletePodcastChannel",
                                "deletePodcastEpisode",
                                "downloadPodcastEpisode",
                                "refreshPodcasts" ->
                                podcasts.handle(method, user, ctx);
                        case "getScanStatus" -> scanner.status();
                        case "getSparrowSonicAnalysisStatus" -> {
                            accounts.requireRole(user, "admin");
                            yield sonicBackfill.status();
                        }
                        case "setSparrowSonicEnabled" -> {
                            accounts.requireRole(user, "admin");
                            MetadataEditor.requirePost(ctx);
                            required(ctx, "enabled");
                            yield sonicBackfill.enable(flag(ctx, "enabled", false));
                        }
                        case "setSparrowSonicAnalysisPaused" -> {
                            accounts.requireRole(user, "admin");
                            MetadataEditor.requirePost(ctx);
                            required(ctx, "paused");
                            yield sonicBackfill.pause(flag(ctx, "paused", false));
                        }
                        case "retrySparrowSonicAnalysis" -> {
                            accounts.requireRole(user, "admin");
                            MetadataEditor.requirePost(ctx);
                            yield sonicBackfill.retry();
                        }
                        case "getSparrowSonicAnalysisFailures" -> {
                            accounts.requireRole(user, "admin");
                            yield sonicBackfill.failures(integer(ctx, "size", 100, 1, 500),
                                    integer(ctx, "offset", 0, 0, Integer.MAX_VALUE));
                        }
                        case "getSparrowHomeAlbums" -> db.read(c -> SonicRadio.homeAlbums(c, user));
                        case "startSparrowRadio", "continueSparrowRadio" ->
                                SonicRadio.handle(db, user, ctx, method.startsWith("continue"));
                        case "reportSparrowListeningEvents" -> TasteProfile.report(db, user, ctx);
                        case "reportSparrowDiagnostic" -> {
                            ctx.header("Cache-Control", "no-store");
                            yield PlayerDiagnostics.submit(db, user, ctx);
                        }
                        case "getSparrowDiagnosticReports" -> {
                            accounts.requireRole(user, "admin");
                            ctx.header("Cache-Control", "no-store");
                            yield PlayerDiagnostics.list(db, integer(ctx, "limit", 25, 1, 100),
                                    integer(ctx, "offset", 0, 0, 256));
                        }
                        case "getSparrowDiagnosticReport" -> {
                            accounts.requireRole(user, "admin");
                            ctx.header("Cache-Control", "no-store");
                            yield PlayerDiagnostics.get(db, required(ctx, "id"));
                        }
                        case "getSparrowTasteProfile" -> db.read(c -> TasteProfile.summary(c, user,
                                Boolean.parseBoolean(param(ctx, "includeVisualization"))));
                        case "resetSparrowTasteProfile" -> {
                            MetadataEditor.requirePost(ctx);
                            yield db.write(c -> TasteProfile.reset(c, user));
                        }
                        case "getSparrowSonicAnalysis" -> {
                            accounts.requireRole(user, "stream");
                            yield db.read(c -> SonicAnalysisStore.describe(c, required(ctx, "id")));
                        }
                        case "getSparrowScanReport" -> {
                            accounts.requireRole(user, "admin");
                            yield scanner.report();
                        }
                        case "getSparrowScanSettings", "setSparrowScanSettings" -> {
                            accounts.requireRole(user, "admin");
                            if (method.startsWith("set")) {
                                MetadataEditor.requirePost(ctx);
                                String startup = required(ctx, "scanOnStart");
                                String online = required(ctx, "onlineMetadata");
                                if (!Set.of("true", "false").contains(startup) || !Set.of("true", "false").contains(online))
                                    throw new ApiError(10, "Expected true or false");
                                int workers = integer(ctx, "workers", ScanSettings.get(db).workers(), 1, 4);
                                yield ScanSettings.set(db, Boolean.parseBoolean(startup), Boolean.parseBoolean(online), workers).response();
                            }
                            yield ScanSettings.get(db).response();
                        }
                        case "getSparrowProviderSettings", "setSparrowProviderSettings" -> {
                            accounts.requireRole(user, "admin");
                            if (method.startsWith("set")) {
                                var updated = ProviderSettings.set(db, accounts, ctx);
                                if (!db.read(Jukebox::enabled)) jukebox.close();
                                yield updated;
                            }
                            yield ProviderSettings.get(db);
                        }
                        case "getSparrowPodcastStorage", "setSparrowPodcastStorage" -> {
                            accounts.requireRole(user, "admin");
                            if (method.startsWith("set")) {
                                MetadataEditor.requirePost(ctx);
                                yield podcasts.setStorage(required(ctx, "directory"));
                            }
                            yield podcasts.storage();
                        }
                        case "getSparrowOidcSettings", "setSparrowOidcSettings" -> {
                            accounts.requireRole(user, "admin");
                            yield method.startsWith("set") ? OidcSettings.set(db, accounts, user, ctx) : OidcSettings.get(accounts);
                        }
                        case "getSparrowLibraryOverview" ->
                                db.read(c -> LibraryExperience.overview(c, user));
                        case "getSparrowListeningChart" ->
                                db.read(c ->
                                        ListeningCharts.chart(
                                                c,
                                                user,
                                                required(ctx, "kind"),
                                                Objects.requireNonNullElse(
                                                        param(ctx, "period"), "all"),
                                                param(ctx, "releaseFrom") == null
                                                        ? null
                                                        : integer(
                                                                ctx, "releaseFrom", null, 1, 9999),
                                                param(ctx, "releaseTo") == null
                                                        ? null
                                                        : integer(ctx, "releaseTo", null, 1, 9999),
                                                integer(ctx, "size", 100, 1, 500)));
                        case "getSparrowListeningActivity" ->
                                db.read(c ->
                                        Map.of(
                                                "listeningActivity",
                                                Map.of(
                                                        "buckets",
                                                        rows(
                                                                c,
                                                                "SELECT source,device_id AS"
                                                                    + " \"deviceId\",timespan,at,play_count"
                                                                    + " AS plays,duration FROM"
                                                                    + " plex_activity WHERE"
                                                                    + " listener=? ORDER BY"
                                                                    + " at,source,device_id",
                                                                user))));
                        case "getSparrowSource" -> PlayerPreferences.source(db);
                        case "getSparrowMetadata", "setSparrowMetadata" -> {
                            accounts.requireRole(user, "admin");
                            yield MetadataEditor.handle(db, ctx, method.startsWith("set"));
                        }
                        case "setSparrowMetadataBatch", "uploadSparrowArtwork",
                                "searchSparrowMetadataMatches", "getSparrowMetadataMatch",
                                "setSparrowMetadataMatch" -> {
                            accounts.requireRole(user, "admin");
                            yield switch (method) {
                                case "setSparrowMetadataBatch" -> MetadataEditor.batch(db, ctx);
                                case "uploadSparrowArtwork" -> MetadataEditor.upload(db, ctx);
                                case "searchSparrowMetadataMatches" -> MetadataMatches.search(db, ctx);
                                case "getSparrowMetadataMatch" -> MetadataMatches.preview(db, ctx);
                                default -> MetadataMatches.set(db, ctx, scanner);
                            };
                        }
                        case "inspectSparrowPlexImport",
                                "uploadSparrowPlexImport",
                                "previewSparrowPlexImport",
                                "commitSparrowPlexImport",
                                "getSparrowPlexImport",
                                "cancelSparrowPlexImport" -> {
                            accounts.requireRole(user, "admin");
                            yield plexAdmin.handle(method, user, ctx);
                        }
                        case "getSparrowArtistMerge", "setSparrowArtistMerge" -> {
                            accounts.requireRole(user, "admin");
                            yield ArtistMerge.handle(db, ctx, method.startsWith("set"));
                        }
                        case "refreshSparrowMetadata" -> {
                            accounts.requireRole(user, "admin");
                            MetadataEditor.requirePost(ctx);
                            String scope = param(ctx, "scope");
                            String id = param(ctx, "id");
                            String bandcampUrl = param(ctx, "bandcampUrl");
                            var bandcamp = ArtworkHttp.bandcamp(bandcampUrl, true);
                            if (bandcampUrl != null && (bandcamp == null || !"edition".equals(scope)))
                                throw new ApiError(10, "Enter a Bandcamp album or track page for this edition");
                            boolean artworkOnly = "true".equals(param(ctx, "artworkOnly"));
                            if (scope != null) {
                                if (!List.of("artist", "edition").contains(scope) || id == null)
                                    throw new ApiError(10, "Expected an artist or edition");
                                db.read(c -> MetadataEditor.get(c, scope, id));
                            } else if (id != null) throw new ApiError(10, "Missing metadata scope");
                            yield scanner.enrich(scope, id, artworkOnly, bandcamp);
                        }
                        case "getSparrowMetadataSettings", "setSparrowMetadataSettings" -> {
                            accounts.requireRole(user, "admin");
                            yield TagWriteback.settings(db, ctx, method.startsWith("set"));
                        }
                        case "getSparrowTagPreview", "writeSparrowTags" -> {
                            accounts.requireRole(user, "admin");
                            yield TagWriteback.handle(db, ctx, method.startsWith("write"), scanner);
                        }
                        case "setSparrowSource" -> {
                            accounts.requireRole(user, "admin");
                            yield PlayerPreferences.setSource(db, ctx);
                        }
                        case "getSparrowPlayerPreferences", "setSparrowPlayerPreferences" -> {
                            boolean defaults = "true".equals(param(ctx, "defaults"));
                            String target = param(ctx, "username");
                            if (target == null) target = user;
                            if (defaults || !target.equals(user))
                                accounts.requireRole(user, "admin");
                            yield method.startsWith("set")
                                    ? PlayerPreferences.setPreferences(db, ctx, target, defaults, user.equals(target))
                                    : PlayerPreferences.preferences(db, target, defaults, user.equals(target));
                        }
                        case "getSparrowRecentPlays" ->
                                db.read(c ->
                                        LibraryExperience.recent(
                                                c, user, integer(ctx, "size", 20, 1, 100)));
                        case "getSparrowWaveform" -> {
                            accounts.requireRole(user, "stream");
                            yield LibraryExperience.waveform(db, required(ctx, "id"));
                        }
                        case "getSparrowLibrarySettings" -> {
                            accounts.requireRole(user, "admin");
                            yield scanner.settings();
                        }
                        case "setSparrowLibrarySettings" -> {
                            accounts.requireRole(user, "admin");
                            if (!ctx.method().name().equals("POST"))
                                throw new ApiError(10, "Use POST to update library settings");
                            yield scanner.setRoots(params(ctx, "root"));
                        }
                        case "startScan" -> {
                            accounts.requireRole(user, "admin");
                            yield scanner.start("true".equals(param(ctx, "full")));
                        }
                        case "getUser",
                                "getUsers",
                                "createUser",
                                "updateUser",
                                "deleteUser",
                                "changePassword" ->
                                accounts.handle(method, user, ctx);
                        case "getMusicFolders" ->
                                Map.of(
                                        "musicFolders",
                                        Map.of(
                                                "musicFolder",
                                                List.of(Map.of("id", 1, "name", "Music"))));
                        case "getIndexes" -> db.read(c -> Browsing.indexes(c, ctx));
                        case "getMusicDirectory" ->
                                db.read(c -> Browsing.musicDirectory(c, required(ctx, "id")));
                        case "getGenres" -> db.read(Browsing::genres);
                        case "getRandomSongs", "getSongsByGenre" ->
                                db.read(c ->
                                        Browsing.songs(c, ctx, method.equals("getRandomSongs")));
                        case "getArtistInfo", "getArtistInfo2", "getAlbumInfo", "getAlbumInfo2" ->
                                db.read(c -> Browsing.info(c, method, ctx));
                        case "getSimilarSongs", "getSimilarSongs2", "getTopSongs" ->
                                db.read(c -> Browsing.related(c, method, ctx));
                        case "getLyrics" -> db.read(c -> Lyrics.legacy(c, ctx));
                        case "getLyricsBySongId" ->
                                Lyrics.byId(db, lyrics, required(ctx, "id"), flag(ctx, "enhanced", false));
                        case "getArtists" -> db.read(c -> Map.of("artists", Catalog.artists(c)));
                        case "getArtist" ->
                                db.read(c ->
                                        Map.of("artist", Catalog.artist(c, required(ctx, "id"))));
                        case "getAlbum" ->
                                db.read(c ->
                                        Map.of("album", Catalog.album(c, required(ctx, "id"))));
                        case "getSong" ->
                                db.read(c ->
                                        Map.of(
                                                "song",
                                                ListenerLibrary.song(
                                                        c, user, required(ctx, "id"))));
                        case "getAlbumList2", "getAlbumList" ->
                                db.read(c ->
                                        albumList(c, ctx, user, method.equals("getAlbumList")));
                        case "search3", "search2" -> {
                            String query = param(ctx, "query");
                            if (query == null) throw new ApiError(10, "Missing query");
                            var pages = new LinkedHashMap<String, CatalogSearch.Page>();
                            for (String kind : List.of("artist", "album", "song")) {
                                pages.put(
                                        kind,
                                        new CatalogSearch.Page(
                                                integer(
                                                        ctx,
                                                        kind + "Offset",
                                                        0,
                                                        0,
                                                        Integer.MAX_VALUE),
                                                integer(ctx, kind + "Count", 20, 0, 500)));
                            }
                            var matches = db.read(c -> search.search(c, query, pages));
                            if (method.equals("search3")) yield matches;
                            var content = (Map<?, ?>) matches.get("searchResult3");
                            @SuppressWarnings("unchecked")
                            var albums = (List<Map<String, Object>>) content.get("album");
                            yield Map.of(
                                    "searchResult2",
                                    Map.of(
                                            "artist",
                                            content.get("artist"),
                                            "album",
                                            Browsing.directories(albums),
                                            "song",
                                            content.get("song")));
                        }
                        case "scrobble" -> recordListens(ctx, user);
                        case "search" -> db.read(c -> Browsing.legacySearch(c, ctx));
                        case "star", "unstar", "setRating" ->
                                db.write(c -> {
                                    if (method.equals("setRating"))
                                        Accounts.requireRole(c, user, "comment_role");
                                    return Annotations.change(c, method, user, ctx);
                                });
                        case "getStarred", "getStarred2" ->
                                db.read(c ->
                                        Annotations.starred(c, user, method.equals("getStarred")));
                        case "savePlayQueue", "savePlayQueueByIndex" ->
                                db.write(c -> Playback.queue(c, method, user, ctx));
                        case "getPlayQueue", "getPlayQueueByIndex" ->
                                db.read(c -> Playback.queue(c, method, user, ctx));
                        case "createBookmark", "deleteBookmark" ->
                                db.write(c -> Playback.bookmarks(c, method, user, ctx));
                        case "getBookmarks" ->
                                db.read(c -> Playback.bookmarks(c, method, user, ctx));
                        case "reportPlayback" -> db.write(c -> Playback.report(c, user, ctx));
                        case "getNowPlaying" -> db.read(Playback::nowPlaying);
                        case "getInternetRadioStations" ->
                                db.read(c -> Community.radio(c, method, user, ctx));
                        case "createInternetRadioStation",
                                "updateInternetRadioStation",
                                "deleteInternetRadioStation" ->
                                db.write(c -> Community.radio(c, method, user, ctx));
                        case "getChatMessages" ->
                                db.read(c -> Community.chat(c, method, user, ctx));
                        case "addChatMessage" ->
                                db.write(c -> Community.chat(c, method, user, ctx));
                        case "getShares" -> db.read(c -> Community.share(c, method, user, ctx));
                        case "createShare", "updateShare", "deleteShare" ->
                                db.write(c -> Community.share(c, method, user, ctx));
                        case "getSonicSimilarTracks" ->
                                db.read(c ->
                                        Sonic.tracks(
                                                c,
                                                required(ctx, "id"),
                                                null,
                                                integer(ctx, "count", 10, 0, 500)));
                        case "findSonicPath" ->
                                db.read(c ->
                                        Sonic.tracks(
                                                c,
                                                required(ctx, "startSongId"),
                                                required(ctx, "endSongId"),
                                                integer(ctx, "count", 25, 2, 500)));
                        case "getSparrowGuestDJ" ->
                                db.read(c -> Sonic.nextAlbum(c, required(ctx, "id"), user));
                        case "getPlaylists" ->
                                db.read(c ->
                                        Map.of(
                                                "playlists",
                                                Map.of(
                                                        "playlist",
                                                        Playlists.summaries(
                                                                c, user, param(ctx, "username")))));
                        case "getPlaylist" ->
                                db.read(c ->
                                        Map.of(
                                                "playlist",
                                                Playlists.get(c, user, required(ctx, "id"))));
                        case "createPlaylist", "updatePlaylist", "deletePlaylist" ->
                                db.write(c -> Playlists.change(c, method, user, ctx));
                        case "getSparrowPlexArchive" ->
                                db.read(c ->
                                        ListenerLibrary.archive(
                                                c,
                                                user,
                                                required(ctx, "type"),
                                                integer(ctx, "offset", 0, 0, Integer.MAX_VALUE),
                                                integer(ctx, "size", 50, 1, 500)));
                        case "getSparrowAlbumGroups" ->
                                db.read(c ->
                                        Map.of(
                                                "albumGroups",
                                                Map.of(
                                                        "group",
                                                        Catalog.albumGroups(
                                                                c,
                                                                required(ctx, "artistId"),
                                                                user,
                                                                flag(ctx, "includeAlbums", false),
                                                                flag(ctx, "includeTracks", false),
                                                                flag(ctx, "includeWaveforms", true)))));
                        case "getSparrowAlbumGroup" ->
                                db.read(c ->
                                        Map.of(
                                                "albumGroup",
                                                Catalog.albumGroup(c, required(ctx, "id"), user)));
                        case "getSparrowRecognition" ->
                                db.read(c ->
                                        Map.of(
                                                "recognition",
                                                one(
                                                        c,
                                                        "SELECT recognition AS evidence FROM"
                                                                + " edition WHERE id=?",
                                                        required(ctx, "id"))));
                        case "setSparrowPreferredEdition" ->
                                db.write(c -> {
                                    Catalog.prefer(
                                            c,
                                            user,
                                            required(ctx, "id"),
                                            required(ctx, "editionId"));
                                    return Map.of();
                                });
                        case "getSparrowYearInReview" ->
                                db.read(c ->
                                        ListenerLibrary.review(
                                                c,
                                                user,
                                                integer(
                                                        ctx,
                                                        "year",
                                                        Year.now(ZoneOffset.UTC).getValue(),
                                                        1,
                                                        9999)));
                        case "getSparrowListeningStats" ->
                                db.read(c -> ListenerLibrary.lifetime(c, user));
                        default -> throw new ApiError(0, "Unsupported endpoint");
                    };
            Responses.send(ctx, format, Responses.containsMediaCredits(result)
                    ? db.read(c -> ArtistNames.decorate(c, Annotations.decorate(c, user, result))) : result);
        } catch (TransferGovernor.Busy e) {
            transfers.recordDeferred();
            ctx.status(429).header("Retry-After", Integer.toString(TransferGovernor.RETRY_SECONDS));
            error(ctx, format, 0, e.getMessage());
        } catch (ApiError e) {
            if (method.equals("getTranscodeStream")) {
                ctx.status(e.code == 40 || e.code == 44 ? 401 : e.code == 50 ? 403 : 400)
                        .result(e.getMessage());
                return;
            }
            error(ctx, format, e.code, e.getMessage());
            if (hlsRequest) ctx.contentType("text/xml; charset=utf-8");
        } catch (Missing e) {
            if (method.equals("getTranscodeStream")) {
                ctx.status(404).result(e.getMessage());
                return;
            }
            error(ctx, format, 70, e.getMessage());
            if (hlsRequest) ctx.contentType("text/xml; charset=utf-8");
        } catch (SQLException e) {
            LoggerFactory.getLogger(Server.class).error("Database error in {}", method, e);
            error(ctx, format, 0, "Database error");
            if (hlsRequest) ctx.contentType("text/xml; charset=utf-8");
        } finally {
            if (interactive) db.background.endInteractive();
            if (foreground) transfers.endForeground(System.nanoTime() - started);
            long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (elapsed >= 2000 && method.matches("[A-Za-z0-9.]{1,64}"))
                LoggerFactory.getLogger(Server.class).warn(
                        "Slow REST handler: {} took {} ms to prepare response (scan active: {})",
                        method, elapsed, scanner.isScanning());
        }
    }

    private static void validateVersion(Context ctx) {
        String version = param(ctx, "v");
        if (version == null) return;
        if (!version.matches("\\d{1,4}\\.\\d{1,4}\\.\\d{1,4}"))
            throw new ApiError(10, "Invalid API version");
        int[] parts = Arrays.stream(version.split("\\.")).mapToInt(Integer::parseInt).toArray();
        if (parts[0] > 1 || parts[0] == 1 && (parts[1] > 16 || parts[1] == 16 && parts[2] > 1))
            throw new ApiError(30, "Client API version is newer than the server");
    }

    private static Map<String, ?> albumList(Connection c, Context ctx, String user, boolean legacy)
            throws SQLException {
        String order =
                switch (required(ctx, "type")) {
                    case "alphabeticalByArtist" -> "lower(artist),lower(name)";
                    case "alphabeticalByName" -> "lower(name),lower(artist)";
                    case "newest" -> "created DESC";
                    case "random" -> "random()";
                    case "byYear" -> "year";
                    case "byGenre" -> "lower(name)";
                    case "starred" ->
                            "(SELECT coalesce(starred,'1970-01-01T00:00:00Z') FROM annotation WHERE listener=? AND"
                                    + " item_id=albums.id) DESC";
                    case "highest" ->
                            "(SELECT " + Annotations.LOCAL_RATING + " FROM annotation WHERE listener=? AND item_id=albums.id)"
                                    + " DESC";
                    case "frequent", "recent" -> "history.rank_value DESC";
                    default -> throw new ApiError(0, "Unsupported album list type");
                };
        String filter = "";
        String join = "";
        var args = new ArrayList<Object>();
        String type = required(ctx, "type");
        if (type.equals("byGenre")) {
            filter =
                    " AND EXISTS(SELECT 1 FROM track t WHERE t.edition_id=albums.id AND"
                            + " t.available=1 AND lower(t.genre)=lower(?))";
            args.add(required(ctx, "genre"));
        }
        if (type.equals("starred") || type.equals("highest")) {
            filter =
                    " AND id IN(SELECT item_id FROM annotation WHERE listener=? AND "
                            + Annotations.LOCAL_RATING + (type.equals("starred") ? ">=4" : ">0")
                            + ")";
            args.add(user);
            args.add(user);
        }
        if (type.equals("frequent") || type.equals("recent")) {
            boolean recent = type.equals("recent");
            join = " JOIN (SELECT edition_id," + (recent ? "max(played_at)" : "count(*)")
                    + " AS rank_value FROM edition_play WHERE listener=?"
                    + (recent ? " AND played_at IS NOT NULL" : "")
                    + " GROUP BY edition_id) history ON history.edition_id=albums.id ";
            args.add(user);
        }
        if (order.equals("year")) {
            int from = integer(ctx, "fromYear", null, 0, 9999);
            int to = integer(ctx, "toYear", null, 0, 9999);
            filter = " AND year BETWEEN ? AND ?";
            args.add(Math.min(from, to));
            args.add(Math.max(from, to));
            if (from > to) order += " DESC";
        }
        args.add(integer(ctx, "size", 10, 0, 500));
        args.add(integer(ctx, "offset", 0, 0, Integer.MAX_VALUE));
        var albums =
                Catalog.editions(
                        c,
                        join + "WHERE \"songCount\">0"
                                + filter
                                + " ORDER BY "
                                + order
                                + ",id LIMIT ? OFFSET ?",
                        args.toArray());
        return Map.of(
                legacy ? "albumList" : "albumList2",
                Map.of("album", legacy ? Browsing.directories(albums) : albums));
    }

    private Map<String, ?> recordListens(Context ctx, String user) throws SQLException {
        var ids = params(ctx, "id");
        var times = params(ctx, "time");
        if (ids.isEmpty()) throw new ApiError(10, "Missing id");
        if (!times.isEmpty() && times.size() != ids.size())
            throw new ApiError(10, "Supply one time per track");
        if (!flag(ctx, "submission", true))
            return db.write(c ->
                    Playback.timeline(
                            c, user, Playback.client(ctx), ids.getFirst(), "playing", 0, 1, true));
        long now = System.currentTimeMillis();
        return db.write(c -> {
            for (int i = 0; i < ids.size(); i++) {
                long at;
                try {
                    at = times.isEmpty() ? now : Long.parseLong(times.get(i));
                } catch (NumberFormatException e) {
                    throw new ApiError(10, "Invalid time");
                }
                Playback.legacyPlay(c, user, Playback.client(ctx), ids.get(i), at);
            }
            return Map.of();
        });
    }

    private void stream(Context ctx, String user) throws Exception {
        var track = db.read(c -> media(c, podcasts, required(ctx, "id")));
        Path path = Path.of((String) track.get("path"));
        try {
            if (!path.equals(path.toRealPath())
                    || Files.size(path) != ((Number) track.get("bytes")).longValue()) {
                throw new Missing("Track changed; rescan the edition");
            }
            String format = param(ctx, "format");
            int bitrate = integer(ctx, "maxBitRate", 0, 0, 4096);
            int cap =
                    db.read(c ->
                            ((Number) Accounts.account(c, user).get("max_bitrate")).intValue());
            if (cap > 0) {
                bitrate = bitrate == 0 ? cap : Math.min(bitrate, cap);
                if ("raw".equals(format) || "flac".equals(format)) format = "mp3";
            }
            long offset = position(ctx, "timeOffset", 0L);
            if (("raw".equals(format) || format == null && bitrate == 0) && offset == 0) {
                RawStream.send(ctx, path, Catalog.mime((String) track.get("suffix")),
                        input -> transfers.playback(db.background.prioritize(input)));
                return;
            }
            if (format == null || format.equals("raw")) format = "mp3";
            String encoder =
                    switch (format) {
                        case "mp3" -> "libmp3lame";
                        case "opus" -> "libopus";
                        case "flac" -> "flac";
                        default ->
                                throw new ApiError(
                                        0, "Supported stream formats: raw, mp3, opus, flac");
                    };
            var output = new ArrayList<>(List.of("-c:a", encoder));
            if (offset > 0) output.addAll(List.of("-ss", Long.toString(offset)));
            if (!format.equals("flac"))
                output.addAll(List.of("-b:a", Math.min(bitrate == 0 ? 192 : bitrate, 320) + "k"));
            output.addAll(List.of("-f", format, "pipe:1"));
            Transcoding.pipe(ctx, path, Catalog.mime(format), output, db.background, transfers);
        } catch (java.nio.file.NoSuchFileException e) {
            throw new Missing("Track is offline");
        }
    }

    private void download(Context ctx, String method, String user, TransferGovernor.Transfer transfer) throws Exception {
        var track = db.read(c -> media(c, podcasts, required(ctx, "id")));
        Path path = Path.of((String) track.get("path"));
        if (!Files.isRegularFile(path)
                || !path.equals(path.toRealPath())
                || Files.size(path) != ((Number) track.get("bytes")).longValue()) {
            throw new Missing("Track changed or unavailable");
        }
        if (!method.equals("download")) {
            boolean cache = method.equals("cacheSparrowAudio");
            String format = required(ctx, "format");
            int cap =
                    db.read(c ->
                            ((Number) Accounts.account(c, user).get("max_bitrate")).intValue());
            int requested = integer(ctx, "maxBitRate", cache ? 192 : 128, 32, 320);
            if (cache && format.equals("raw")) {
                // A queue cache follows the same bitrate restrictions as live playback.
                if (cap == 0) {
                    RawStream.send(ctx, path, Catalog.mime((String) track.get("suffix")), transfer::wrap);
                    return;
                }
                format = "mp3";
                requested = Math.min(cap, 320);
            }
            downloadEncodes.send(
                    ctx,
                    path,
                    path + ":" + track.get("sha256") + ":" + Files.getLastModifiedTime(path),
                    format,
                    cap > 0 ? Math.min(cap, requested) : requested,
                    db.background, transfer);
        } else RawStream.send(ctx, path, Catalog.mime((String) track.get("suffix")), transfer::wrap);
    }

    static Map<String, Object> media(Connection c, Podcasts podcasts, String id)
            throws SQLException {
        var matches =
                rows(
                        c,
                        "SELECT path,suffix,bytes,sha256 FROM track WHERE id=? AND available=1",
                        id);
        if (!matches.isEmpty()) return matches.getFirst();
        return podcasts.media(c, id);
    }

    static List<String> params(Context ctx, String name) {
        var query = ctx.queryParams(name);
        // Binary snapshot uploads must never be materialized as form parameters.
        if ("application/octet-stream".equals(ctx.contentType())) return query;
        return query.isEmpty() ? ctx.formParams(name) : query;
    }

    static String param(Context ctx, String name) {
        var values = params(ctx, name);
        return values.isEmpty() ? null : values.getFirst();
    }

    static String required(Context ctx, String name) {
        String value = param(ctx, name);
        if (value == null || value.isBlank()) throw new ApiError(10, "Missing " + name);
        return value;
    }

    static boolean flag(Context ctx, String name, boolean fallback) {
        String value = param(ctx, name);
        if (value == null) return fallback;
        if (value.equalsIgnoreCase("true") || value.equals("1")) return true;
        if (value.equalsIgnoreCase("false") || value.equals("0")) return false;
        throw new ApiError(10, "Invalid " + name);
    }

    static long position(Context ctx, String name, Long fallback) {
        if (param(ctx, name) == null && fallback != null) return fallback;
        try {
            long value = Long.parseLong(required(ctx, name));
            if (value >= 0) return value;
        } catch (NumberFormatException ignored) {
        }
        throw new ApiError(10, "Invalid " + name);
    }

    static int integer(Context ctx, String name, Integer fallback, int min, int max) {
        if (param(ctx, name) == null && fallback != null) return fallback;
        try {
            int value = Integer.parseInt(required(ctx, name));
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // Report malformed and out-of-range parameters with the same API error.
        }
        throw new ApiError(10, "Invalid " + name);
    }

    private static void error(Context ctx, String format, int code, String message)
            throws Exception {
        Responses.send(ctx, format, Map.of("error", Map.of("code", code, "message", message)));
    }

    static final class ApiError extends RuntimeException {
        final int code;

        ApiError(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
