package com.sidpatchy.sparrow.server;

import com.sidpatchy.sparrow.sonic.*;
import io.javalin.http.Context;
import kotlin.random.Random;
import kotlinx.serialization.json.Json;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.sidpatchy.sparrow.server.Database.*;
import static com.sidpatchy.sparrow.server.Server.*;

/** Listener-scoped radio station state, with retry-safe batch creation. */
final class SonicRadio {
    private record Observation(String id, double fraction) {}
    private record Request(String stationId, Long revision, String seed, int count, List<Observation> played) {}
    private record Tuning(String preset, String feedbackTrackId, int direction, List<String> referenceTrackIds,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                          List<String> excludedTrackIds) {
        Tuning {
            if (excludedTrackIds == null) excludedTrackIds = List.of();
        }
        static final Tuning DEFAULT = new Tuning("", "", 0, List.of(), List.of());
    }
    private record Selection(List<String> ids, Map<String, String> reasons) {}
    private record Activity(int total, int recent, long lastPlay) {
        static final Activity UNPLAYED = new Activity(0, 0, 0);
    }
    private record Snapshot(RadioState state, List<AnalyzedTrack> catalog, List<TrackTaste> evidence,
                            Tuning tuning, Map<String, Activity> activity, Map<String, ?> previous) {}
    private static final long DAY = 86_400_000L;

    static Map<String, ?> handle(Database db, String user, Context ctx, boolean continuing) throws SQLException {
        MetadataEditor.requirePost(ctx);
        String requestId = required(ctx, "requestId");
        if (requestId.length() > 128 || requestId.codePoints().anyMatch(Character::isISOControl))
            throw new ApiError(10, "Invalid radio request ID");
        var request = new Request(continuing ? required(ctx, "stationId") : null,
                continuing ? position(ctx, "revision", null) : null,
                continuing ? null : param(ctx, "seedId"),
                integer(ctx, "count", 25, 1, 500), observations(param(ctx, "played")));
        String artistSeed = continuing ? null : param(ctx, "artistSeedId");
        int variety = integer(ctx, "variety", 1, 0, 2);
        int artistGap = integer(ctx, "artistGap", 0, 0, 8);
        if (artistSeed != null && request.seed() != null)
            throw new ApiError(10, "Choose a track or an artist seed");
        var tuning = continuing ? Tuning.DEFAULT : tuning(ctx);
        boolean prepare = !continuing && "true".equals(param(ctx, "prepare"));
        String requestJson = !tuning.equals(Tuning.DEFAULT)
                ? PlexImport.json(List.of(request, Objects.toString(artistSeed, ""), variety, artistGap, tuning))
                : artistSeed == null && variety == 1 && artistGap == 0
                ? PlexImport.json(request)
                : PlexImport.json(List.of(request, Objects.toString(artistSeed, ""), variety, artistGap));
        var snapshot = db.read(c -> {
            requireEnabled(c, user);
            var previous = previous(c, user, requestId, requestJson);
            if (previous != null) return new Snapshot(null, List.of(), List.of(), tuning, Map.of(), previous);
            RadioState state = continuing ? state(station(c, user, request)) : null;
            Tuning effective = continuing ? initialTuning(c, user, request.stationId()) : tuning;
            long now = System.currentTimeMillis();
            var activity = effective.preset().isEmpty() ? Map.<String, Activity>of() : activity(c, user, now);
            return new Snapshot(state, catalog(c, user), TasteProfile.evidence(c, user, now), effective, activity, null);
        });
        if (snapshot.previous() != null) return snapshot.previous();
        if (!continuing && request.seed() != null && snapshot.catalog().stream()
                .noneMatch(t -> t.getTrack().getId().equals(request.seed())))
            throw new Missing("Radio seed is not available");

        // Ranking is deliberately outside the SQL write transaction.
        var played = request.played().stream().map(p -> new PlayedTrack(p.id(), p.fraction())).toList();
        var engine = Recommendations.INSTANCE;
        String seed = request.seed();
        if (artistSeed != null) {
            var seeds = snapshot.catalog().stream()
                    .filter(t -> artistSeed.equals(t.getTrack().getArtistId()) && !Objects.equals(t.getTrack().getRating(), 1))
                    .toList();
            if (seeds.isEmpty()) throw new Missing("No available tracks for this artist seed");
            seed = seeds.get(Random.Default.nextInt(seeds.size())).getTrack().getId();
        }
        var taste = new HashMap<>(TasteLearning.INSTANCE.scores(snapshot.catalog(), snapshot.evidence()));
        var candidates = stationCandidates(snapshot, taste, seed);
        guideByCollection(snapshot, taste);
        steer(snapshot, taste);
        var batch = continuing
                ? engine.continuePersonalRadio(candidates, snapshot.state(), played, request.count(), taste, Random.Default)
                : engine.startPersonalRadio(candidates, seed, played, request.count(), variety, artistGap, taste, Random.Default);
        var ids = batch.getTracks().stream().map(t -> t.getTrack().getId()).toList();
        var selection = new Selection(ids, reasons(batch.getTracks(), snapshot));
        // Preparing a cold start is a read: it must not create a session, move a cursor or train taste.
        if (prepare) return db.read(c -> {
            requireEnabled(c, user);
            return response(c, "", 0, selection);
        });
        var anchor = batch.getState().getAnchor();
        String anchorId = anchor == null ? null : anchor.getTrack().getId();
        String serialized = Json.Default.encodeToString(RadioState.Companion.serializer(), batch.getState());
        return db.write(c -> {
            requireEnabled(c, user);
            var previous = previous(c, user, requestId, requestJson);
            if (previous != null) return previous;
            String id = request.stationId();
            long revision = 1;
            long now = System.currentTimeMillis();
            if (continuing) {
                station(c, user, request);
                revision = request.revision() + 1;
                update(c, """
                        UPDATE sonic_station SET revision=?,state=?,updated=?,anchor_id=? WHERE id=? AND listener=?
                        """, revision, serialized, now, anchorId, id, user);
            } else {
                id = UUID.randomUUID().toString();
                update(c, "INSERT INTO sonic_station(id,listener,revision,state,updated,anchor_id) VALUES(?,?,?,?,?,?)",
                        id, user, revision, serialized, now, anchorId);
            }
            update(c, """
                    INSERT INTO sonic_radio_batch(listener,request_id,station_id,revision,request,tracks)
                    VALUES(?,?,?,?,?,?)
                    """, user, requestId, id, revision, requestJson,
                    selection.reasons().isEmpty() ? PlexImport.json(ids) : PlexImport.json(selection));
            return response(c, id, revision, selection);
        });
    }

    private static Tuning tuning(Context ctx) {
        String preset = Objects.toString(param(ctx, "preset"), "");
        if (!Set.of("", "repeat", "rediscover", "deepCuts", "comfort", "release", "unwind", "focus", "pool").contains(preset))
            throw new ApiError(10, "Unknown radio preset");
        String feedbackId = Objects.toString(param(ctx, "feedbackTrackId"), "");
        int direction = integer(ctx, "feedbackDirection", 0, -1, 1);
        if (feedbackId.isEmpty() != (direction == 0) || feedbackId.length() > 128)
            throw new ApiError(10, "Invalid radio feedback");
        return new Tuning(preset, feedbackId, direction, trackIds(param(ctx, "referenceTrackIds"), 12),
                trackIds(param(ctx, "excludedTrackIds"), 128));
    }

    private static List<String> trackIds(String references, int limit) {
        try {
            var ids = references == null ? List.<String>of() : Responses.JSON.readValue(references,
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
            if (ids == null || ids.size() > limit || ids.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 128))
                throw new ApiError(10, "Invalid station tracks");
            return ids.stream().distinct().toList();
        } catch (java.io.IOException e) {
            throw new ApiError(10, "Invalid station tracks");
        }
    }

    private static Tuning initialTuning(Connection c, String user, String stationId) throws SQLException {
        var original = rows(c, """
                SELECT request FROM sonic_radio_batch
                WHERE listener=? AND station_id=? AND revision=1
                """, user, stationId);
        if (original.isEmpty()) return Tuning.DEFAULT;
        try {
            var encoded = Responses.JSON.readTree((String) original.getFirst().get("request"));
            return encoded.isArray() && encoded.size() == 5
                    ? Responses.JSON.treeToValue(encoded.get(4), Tuning.class) : Tuning.DEFAULT;
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid saved radio tuning", e);
        }
    }

    private static Map<String, Activity> activity(Connection c, String user, long now) throws SQLException {
        var activity = new HashMap<String, Activity>();
        for (var row : rows(c, """
                SELECT id, count(*) AS total, sum(at >= ?) AS recent, max(at) AS latest FROM (
                    SELECT track_id AS id, played_at AS at FROM listen WHERE listener=?
                    UNION ALL
                    SELECT l.track_id AS id, h.played_at AS at FROM plex_event h
                    JOIN plex_link l ON l.source=h.source AND l.guid=h.guid
                    WHERE h.listener=? AND h.played_at IS NOT NULL
                ) play WHERE id IS NOT NULL GROUP BY id
                """, now - 45 * DAY, user, user)) {
            activity.put((String) row.get("id"), new Activity(((Number) row.get("total")).intValue(),
                    ((Number) row.get("recent")).intValue(), ((Number) row.get("latest")).longValue()));
        }
        return activity;
    }

    static Map<String, ?> homeAlbums(Connection c, String user) throws SQLException {
        requireEnabled(c, user);
        long now = System.currentTimeMillis();
        var history = activity(c, user, now);
        var byGroup = new HashMap<String, Activity>();
        for (var row : rows(c, """
                SELECT t.id,e.group_id FROM track t JOIN catalog_edition e ON t.edition_id=e.id WHERE t.available=1
                """)) {
            var plays = history.get(row.get("id"));
            if (plays != null) byGroup.merge((String) row.get("group_id"), plays, (a, b) ->
                    new Activity(a.total() + b.total(), a.recent() + b.recent(), Math.max(a.lastPlay(), b.lastPlay())));
        }
        var seen = new HashSet<Object>();
        var shelves = new LinkedHashMap<String, List<Map<String, Object>>>();
        var collection = new ArrayList<Map<String, Object>>();
        Map<String, Object> anchor = null;
        long latest = 0;
        for (var album : Catalog.editions(c, "WHERE \"songCount\">0 ORDER BY \"songCount\" DESC,id")) {
            Object group = album.get("sparrowAlbumGroupId");
            if (!seen.add(group)) continue;
            collection.add(album);
            var plays = byGroup.getOrDefault(group, Activity.UNPLAYED);
            int substantial = Math.max(2, ((Number) album.get("songCount")).intValue() / 2);
            if (plays.total() >= substantial && plays.lastPlay() > latest) {
                anchor = album;
                latest = plays.lastPlay();
            }
            String shelf = plays.total() == 0 ? "unexplored"
                    : plays.lastPlay() < now - 120 * DAY && plays.total() >= substantial ? "rediscover"
                    : plays.recent() >= substantial ? "repeat" : null;
            if (shelf != null) shelves.computeIfAbsent(shelf, unused -> new ArrayList<>()).add(album);
        }
        var random = new java.util.Random(now / DAY ^ user.hashCode());
        if (anchor != null) {
            collection.remove(anchor);
            if (anchor.get("year") instanceof Number year && year.intValue() > 0) {
                var era = new ArrayList<Map<String, Object>>();
                for (var album : collection)
                    if (album.get("year") instanceof Number other && other.intValue() / 10 == year.intValue() / 10)
                        era.add(album);
                if (!era.isEmpty()) shelves.put("era", era);
            }
            var profiles = albumProfiles(c);
            var source = profiles.get(anchor.get("sparrowAlbumGroupId"));
            if (source != null) {
                var distances = new HashMap<Object, Double>();
                for (var album : collection) {
                    var group = album.get("sparrowAlbumGroupId");
                    var profile = profiles.get(group);
                    if (profile == null) continue;
                    var similarity = Recommendations.INSTANCE.similarity(source, profile);
                    if (similarity != null) distances.put(group, 1 - similarity);
                }
                var similar = collection.stream().filter(a -> distances.containsKey(a.get("sparrowAlbumGroupId")))
                        .sorted(Comparator.comparingDouble(a -> distances.get(a.get("sparrowAlbumGroupId"))))
                        .limit(24).toList();
                if (!similar.isEmpty()) shelves.put("similar", new ArrayList<>(similar));
            }
        }
        var order = new ArrayList<>(shelves.keySet());
        Collections.shuffle(order, random);
        var picks = new LinkedHashMap<String, List<Map<String, Object>>>();
        for (var name : order) {
            var albums = shelves.get(name);
            if (!name.equals("similar")) Collections.shuffle(albums, random);
            picks.put(name, albums.subList(0, Math.min(36, albums.size())));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("shelves", picks);
        if (anchor != null) result.put("anchor", anchor);
        return Map.of("homeAlbums", result);
    }

    // Average across a record, so an atypical intro cannot stand in for the album.
    private static Map<String, List<Double>> albumProfiles(Connection c) throws SQLException {
        var sums = new HashMap<String, double[]>();
        for (var row : rows(c, """
                SELECT e.group_id,t.audio_hash,t.sonic_features,s.features,s.version,s.duration_seconds
                FROM track t JOIN catalog_edition e ON e.id=t.edition_id
                LEFT JOIN sonic_analysis s ON s.audio_hash=t.audio_hash AND s.version=? WHERE t.available=1
                """, SonicAnalysisStore.ANALYSIS_VERSION)) {
            var audio = SonicAnalysisStore.read(row);
            if (audio == null || audio.getFeatures().size() != 6) continue;
            var sum = sums.computeIfAbsent((String) row.get("group_id"), ignored -> new double[7]);
            for (int i = 0; i < 6; i++) sum[i] += audio.getFeatures().get(i);
            sum[6]++;
        }
        var result = new HashMap<String, List<Double>>();
        sums.forEach((id, sum) -> {
            if (sum[6] >= 2) result.put(id, Arrays.stream(sum, 0, 6).map(v -> v / sum[6]).boxed().toList());
        });
        return result;
    }

    private static List<AnalyzedTrack> stationCandidates(Snapshot snapshot, Map<String, Double> taste, String seed) {
        String preset = snapshot.tuning().preset();
        var excluded = Set.copyOf(snapshot.tuning().excludedTrackIds());
        var catalog = snapshot.catalog().stream().filter(t -> !excluded.contains(t.getTrack().getId())).toList();
        if (preset.isEmpty()) return catalog;
        var references = Set.copyOf(snapshot.tuning().referenceTrackIds());
        if (preset.equals("pool")) return catalog.stream().filter(t -> references.contains(t.getTrack().getId())).toList();
        if (Set.of("release", "unwind", "focus").contains(preset))
            return intensityMix(catalog, references, preset, taste);
        long dormant = System.currentTimeMillis() - 180 * DAY;
        var familiarArtists = new HashSet<String>();
        for (var entry : catalog) {
            var track = entry.getTrack();
            if (snapshot.activity().getOrDefault(track.getId(), Activity.UNPLAYED).total() >= 3
                    || Objects.equals(track.getRating(), 5)) familiarArtists.add(track.getArtist());
        }
        var preferred = new ArrayList<AnalyzedTrack>();
        for (var entry : catalog) {
            var track = entry.getTrack();
            if (Objects.equals(track.getRating(), 1)) continue;
            var history = snapshot.activity().getOrDefault(track.getId(), Activity.UNPLAYED);
            double boost = switch (preset) {
                case "comfort" -> references.contains(track.getId()) ? 1 :
                        track.getStarred() || track.getRating() != null && track.getRating() >= 4 ? .9 :
                        history.total() > 0 && taste.getOrDefault(track.getId(), 0.) >= -.25
                                ? .35 + Math.min(.6, history.total() * .12) : 0;
                case "repeat" -> history.recent() > 0 ? 0.4 + Math.min(0.6, history.recent() * 0.15) : 0;
                case "rediscover" -> history.total() > 0 && history.lastPlay() < dormant
                        ? 0.4 + Math.min(0.6, history.total() * 0.1) : 0;
                case "deepCuts" -> history.total() <= 1
                        ? (familiarArtists.contains(track.getArtist()) ? 0.9 : 0.45) : 0;
                default -> 0;
            };
            if (boost > 0) {
                preferred.add(entry);
                taste.merge(track.getId(), boost, (old, added) -> Math.clamp(old * 0.45 + added, -1.0, 1.0));
            }
        }
        // Avoid turning a new listener's station into a loop through a handful of tracks.
        if (preset.equals("comfort")) return preferred;
        if (preferred.size() < 12) return catalog;
        for (var entry : catalog) {
            if (Objects.equals(entry.getTrack().getId(), seed) && !preferred.contains(entry)) preferred.add(entry);
        }
        return preferred;
    }

    // PCM-v1 contains five normalized bands followed by RMS. Rank within the listener's
    // collection; a mastering level is not a mood label. Explicit examples supersede this proxy.
    private static List<AnalyzedTrack> intensityMix(List<AnalyzedTrack> catalog, Set<String> ids,
                                                    String preset, Map<String, Double> taste) {
        var references = catalog.stream().filter(t -> ids.contains(t.getTrack().getId())).toList();
        var scores = new HashMap<String, Double>();
        for (var entry : catalog) {
            var track = entry.getTrack();
            if (Objects.equals(track.getRating(), 1)) continue;
            var analysis = entry.getAnalysis();
            double score;
            if (!references.isEmpty()) {
                score = references.stream().mapToDouble(ref -> {
                    if (ref == entry) return 1;
                    if (analysis != null && ref.getAnalysis() != null) {
                        Double similarity = Recommendations.INSTANCE.similarity(
                                analysis.getFeatures(), ref.getAnalysis().getFeatures());
                        if (similarity != null) return similarity;
                    }
                    return track.getArtist().equalsIgnoreCase(ref.getTrack().getArtist()) ? .8 : 0;
                }).max().orElse(0);
                if (score <= 0) continue;
            } else {
                if (analysis == null || analysis.getFeatures().size() != 6) continue;
                var f = analysis.getFeatures();
                double energy = f.get(5) + .3 * f.get(3) + .2 * f.get(4);
                score = switch (preset) {
                    case "release" -> energy;
                    case "unwind" -> -energy;
                    default -> -Math.abs(energy - .2);
                };
            }
            scores.put(track.getId(), score + .05 * taste.getOrDefault(track.getId(), 0.));
        }
        if (scores.isEmpty()) return List.of();
        int count = Math.max(Math.max(3, references.size()), scores.size() / 4);
        return catalog.stream().filter(t -> scores.containsKey(t.getTrack().getId()))
                .sorted(Comparator.comparingDouble((AnalyzedTrack t) -> ids.contains(t.getTrack().getId())
                        ? Double.MAX_VALUE : scores.get(t.getTrack().getId())).reversed()).limit(count).toList();
    }

    private static void steer(Snapshot snapshot, Map<String, Double> taste) {
        var tuning = snapshot.tuning();
        if (tuning.direction() == 0) return;
        var source = snapshot.catalog().stream()
                .filter(t -> t.getTrack().getId().equals(tuning.feedbackTrackId())).findFirst().orElse(null);
        if (source == null) return;
        for (var candidate : snapshot.catalog()) {
            Double similarity = source.getAnalysis() != null && candidate.getAnalysis() != null
                    ? Recommendations.INSTANCE.similarity(source.getAnalysis().getFeatures(), candidate.getAnalysis().getFeatures())
                    : null;
            double affinity = similarity != null ? Math.max(0, similarity)
                    : (source.getTrack().getArtist().equalsIgnoreCase(candidate.getTrack().getArtist()) ? 0.65 : 0);
            double bias = tuning.direction() * affinity * affinity;
            if (bias != 0) taste.merge(candidate.getTrack().getId(), bias, (old, added) -> Math.clamp(old + added, -1.0, 1.0));
        }
    }

    private static void guideByCollection(Snapshot snapshot, Map<String, Double> taste) {
        var ids = Set.copyOf(snapshot.tuning().referenceTrackIds());
        if (ids.isEmpty()) return;
        var reference = snapshot.catalog().stream()
                .filter(t -> ids.contains(t.getTrack().getId()) && t.getAnalysis() != null).toList();
        if (reference.isEmpty()) return;
        for (var candidate : snapshot.catalog()) {
            if (candidate.getAnalysis() == null) continue;
            double affinity = reference.stream()
                    .map(t -> Recommendations.INSTANCE.similarity(t.getAnalysis().getFeatures(),
                            candidate.getAnalysis().getFeatures()))
                    .filter(Objects::nonNull).mapToDouble(value -> Math.max(0.0, value)).average().orElse(0);
            taste.merge(candidate.getTrack().getId(), affinity * 0.65,
                    (old, added) -> Math.clamp(old * 0.45 + added, -1.0, 1.0));
        }
    }

    private static Map<String, String> reasons(List<AnalyzedTrack> entries, Snapshot snapshot) {
        var reasons = new HashMap<String, String>();
        String preset = snapshot.tuning().preset();
        for (var entry : entries) {
            String id = entry.getTrack().getId();
            var activity = snapshot.activity().getOrDefault(id, Activity.UNPLAYED);
            String reason = switch (preset) {
                case "repeat" -> activity.recent() > 0 ? "recentRotation" : null;
                case "rediscover" -> activity.total() > 0 &&
                        activity.lastPlay() < System.currentTimeMillis() - 180 * DAY ? "longUnheard" : null;
                case "deepCuts" -> activity.total() <= 1 ? "rarelyPlayed" : null;
                default -> null;
            };
            if (reason != null) reasons.put(id, reason);
        }
        return reasons;
    }

    private static void requireEnabled(Connection c, String user) throws SQLException {
        Accounts.requireRole(c, user, "stream");
        if (!EmbeddedSonic.enabled(c)) throw new ApiError(0, "Sparrow Sonic is disabled");
    }

    private static Map<String, Object> station(Connection c, String user, Request request) throws SQLException {
        var rows = rows(c, "SELECT revision,state FROM sonic_station WHERE id=? AND listener=?",
                request.stationId(), user);
        if (rows.isEmpty()) throw new Missing("Radio station not found");
        var row = rows.getFirst();
        if (((Number) row.get("revision")).longValue() != request.revision())
            throw new ApiError(10, "Radio station has advanced; retry with the original request ID or current revision");
        return row;
    }

    private static RadioState state(Map<String, Object> row) throws SQLException {
        try {
            return Json.Default.decodeFromString(RadioState.Companion.serializer(), (String) row.get("state"));
        } catch (RuntimeException e) {
            throw new SQLException("Invalid saved radio state", e);
        }
    }

    private static Map<String, ?> previous(Connection c, String user, String requestId, String request)
            throws SQLException {
        var previous = rows(c, """
                SELECT station_id,revision,request,tracks FROM sonic_radio_batch
                WHERE listener=? AND request_id=?
                """, user, requestId);
        if (previous.isEmpty()) return null;
        var row = previous.getFirst();
        if (!request.equals(row.get("request"))) throw new ApiError(10, "Radio request ID was already used");
        try {
            var json = Responses.JSON.readTree((String) row.get("tracks"));
            var selection = json.isArray()
                    ? new Selection(Responses.JSON.convertValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}),
                        Map.of())
                    : Responses.JSON.treeToValue(json, Selection.class);
            return response(c, (String) row.get("station_id"), ((Number) row.get("revision")).longValue(), selection);
        } catch (java.io.IOException e) {
            throw new SQLException("Invalid saved radio batch", e);
        }
    }

    private static Map<String, ?> response(Connection c, String id, long revision, Selection selection)
            throws SQLException {
        var songs = EmbeddedSonic.hydrateIds(c, selection.ids());
        var response = new LinkedHashMap<String, Object>();
        response.put("stationId", id);
        response.put("revision", revision);
        response.put("entry", selection.ids().stream().map(songs::get).filter(Objects::nonNull).toList());
        if (!selection.reasons().isEmpty()) response.put("reason", selection.reasons().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(reason -> Map.of("trackId", reason.getKey(), "kind", reason.getValue())).toList());
        return Map.of("sonicRadio", response);
    }

    private static List<Observation> observations(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var items = Responses.JSON.readTree(json);
            if (!items.isArray() || items.size() > 128) throw new IllegalArgumentException();
            var result = new ArrayList<Observation>();
            for (var item : items) {
                String id = item.path("id").asText();
                var fraction = item.path("fraction");
                double heard = fraction.isMissingNode() ? 1.0 : fraction.asDouble(Double.NaN);
                if (id.isBlank() || id.length() > 128 || !Double.isFinite(heard) || heard < 0 || heard > 1)
                    throw new IllegalArgumentException();
                result.add(new Observation(id, heard));
            }
            return result;
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new ApiError(10, "Expected up to 128 ordered played-track observations with fractions from 0 to 1");
        }
    }

    private static List<AnalyzedTrack> catalog(Connection c, String user) throws SQLException {
        var annotations = Annotations.listenerState(c, user);
        var result = new ArrayList<AnalyzedTrack>();
        for (var row : rows(c, """
                SELECT t.id,t.title,t.artist,t.genre,g.title AS album,e.id AS album_id,
                    CASE WHEN lower(t.artist)=lower(a.name) THEN a.id END AS artist_id,
                    t.seconds,t.disc,t.position,t.bytes,t.sha256,t.audio_hash,t.sonic_features,
                    s.version,s.features,s.opening,s.closing,s.duration_seconds
                FROM catalog_track t JOIN edition e ON e.id=t.edition_id
                JOIN catalog_group g ON g.id=e.group_id
                JOIN catalog_artist a ON a.id=g.artist_id
                LEFT JOIN sonic_analysis s ON s.audio_hash=t.audio_hash AND s.version=?
                WHERE t.available=1 ORDER BY t.id
                """, SonicAnalysisStore.ANALYSIS_VERSION)) {
            String id = (String) row.get("id");
            var state = annotations.getOrDefault(id, Map.of());
            Integer rating = state.get("rating") instanceof Number n && n.intValue() > 0 ? n.intValue() : null;
            var track = new CatalogTrack(id, (String) row.get("title"), (String) row.get("artist"),
                    (String) row.get("album"), (String) row.get("album_id"), (String) row.get("artist_id"),
                    ((Number) row.get("seconds")).intValue(), ((Number) row.get("disc")).intValue(),
                    ((Number) row.get("position")).intValue(), ((Number) row.get("bytes")).longValue(),
                    (String) row.get("sha256"), state.containsKey("starred"), rating);
            result.add(new AnalyzedTrack(track, SonicAnalysisStore.read(row),
                    row.containsKey("audio_hash") ? AudioKind.ORIGINAL : null, (String) row.get("genre")));
        }
        return result;
    }
}
