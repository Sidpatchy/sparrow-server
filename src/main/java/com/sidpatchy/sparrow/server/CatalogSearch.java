package com.sidpatchy.sparrow.server;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.ByteBuffersDirectory;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/** Disposable Lucene index of one committed SQL catalog revision, shared between requests. */
final class CatalogSearch implements AutoCloseable {
    private final StandardAnalyzer analyzer = new StandardAnalyzer();
    private final Map<Long, Snapshot> snapshots = new HashMap<>();
    // During a scan, searches can see several different committed revisions.
    // Bound foreground builders separately so a paused warmer cannot block them.
    private final Semaphore foregroundBuild = new Semaphore(1, true);
    private long latest = -1;
    private final BackgroundWork priority;
    private volatile boolean closing;
    private Thread warmer;

    CatalogSearch(Database database) {
        priority = database.background;
    }

    void start(Database database) {
        warmer = Thread.startVirtualThread(() -> database.background.run(() -> {
            while (!closing && !Thread.currentThread().isInterrupted()) {
                try {
                    BackgroundWork.checkpoint();
                    database.read(db -> {
                        warm(db);
                        return null;
                    });
                    if (!closing) Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (SQLException e) {
                    if (closing || Thread.currentThread().isInterrupted()) return;
                    org.slf4j.LoggerFactory.getLogger(CatalogSearch.class).warn("Search index preparation failed", e);
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }));
    }

    private static long revision(Connection db) throws SQLException {
        return ((Number) Database.one(db, "SELECT revision FROM catalog_state").get("revision")).longValue();
    }

    record Page(int offset, int count) {}

    void warm(Connection db) throws SQLException {
        try (var lease = acquire(db, revision(db), false)) {
            lease.reader();
        }
    }

    Map<String, ?> search(Connection db, String text, Map<String, Page> pages)
            throws SQLException {
        if ((text.isBlank() || text.equals("\"\""))
                && pages.get("artist").count() == 0
                && pages.get("album").count() == 0) {
            Page songs = pages.get("song");
            return Map.of("searchResult3", Map.of(
                    "artist", List.of(), "album", List.of(),
                    "song", Catalog.songPage(db, songs.count(), songs.offset())));
        }
        return indexedSearch(db, text, pages);
    }

    private Map<String, ?> indexedSearch(Connection db, String text, Map<String, Page> pages)
            throws SQLException {
        try (var lease = acquire(db, revision(db), true)) {
            var reader = lease.reader();
            var terms = new BooleanQuery.Builder();
            int count = 0;
            try (var stream = analyzer.tokenStream("text", text)) {
                var term = stream.addAttribute(CharTermAttribute.class);
                stream.reset();
                while (stream.incrementToken() && count < 64) {
                    terms.add(
                            new PrefixQuery(new Term("text", term.toString())),
                            BooleanClause.Occur.MUST);
                    count++;
                }
                stream.end();
            }
            Query query = terms.build();
            if (count == 0)
                query =
                        text.isBlank() || text.equals("\"\"")
                                ? MatchAllDocsQuery.INSTANCE
                                : MatchNoDocsQuery.INSTANCE;
            var searcher = new IndexSearcher(reader);
            var result = new LinkedHashMap<String, Object>();
            for (var page : pages.entrySet()) {
                String kind = page.getKey();
                var matches = new ArrayList<Map<String, Object>>();
                result.put(kind, matches);
                int offset = page.getValue().offset();
                int limit =
                        (int) Math.min(reader.maxDoc(), (long) offset + page.getValue().count());
                if (limit <= offset) continue;
                var filtered =
                        new BooleanQuery.Builder()
                                .add(query, BooleanClause.Occur.MUST)
                                .add(
                                        new TermQuery(new Term("kind", kind)),
                                        BooleanClause.Occur.FILTER)
                                .build();
                var hits = searcher.search(filtered, limit).scoreDocs;
                var stored = reader.storedFields();
                var ids = new ArrayList<String>();
                for (int i = offset; i < hits.length; i++)
                    ids.add(stored.document(hits[i].doc).get("id"));
                if (ids.isEmpty()) continue;
                String in = "(" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
                List<Map<String, Object>> found = switch (kind) {
                    case "artist" -> Catalog.artistSummaries(db, in, ids.toArray());
                    case "album" -> Catalog.editions(db, "WHERE id IN " + in, ids.toArray());
                    case "song" -> Catalog.songs(db, "WHERE t.id IN " + in, ids.toArray());
                    default -> throw new IllegalArgumentException(kind);
                };
                var byId = new HashMap<String, Map<String, Object>>();
                for (var row : found) byId.put((String) row.get("id"), row);
                for (String id : ids) if (byId.containsKey(id)) matches.add(byId.get(id));
            }
            return Map.of("searchResult3", result);
        } catch (IOException e) {
            throw new SQLException("Search index unavailable", e);
        }
    }

    private record Index(ByteBuffersDirectory directory, DirectoryReader reader) implements AutoCloseable {
        @Override public void close() throws IOException {
            try {
                reader.close();
            } finally {
                directory.close();
            }
        }
    }

    private Index build(Connection db, BooleanSupplier requested) throws SQLException, IOException {
        var next = new ByteBuffersDirectory();
        try {
            var names = ArtistNames.names(db);
            try (var writer = new IndexWriter(next, new IndexWriterConfig(analyzer))) {
                add(
                        db, names, requested,
                        writer,
                        "artist",
                        """
                          SELECT i.primary_id,a.name || CASE WHEN a.name<>original.name THEN ' ' || original.name ELSE '' END,a.name
                         FROM artist_identity i JOIN catalog_artist a ON a.id=i.id JOIN artist original ON original.id=i.id
                         WHERE EXISTS(SELECT 1 FROM catalog_group g JOIN edition e ON e.group_id=g.id
                         JOIN track t ON t.edition_id=e.id WHERE t.available=1 AND g.artist_id=i.primary_id)
                         ORDER BY i.primary_id,i.id
                        """);
                add(
                        db, names, requested,
                        writer,
                        "album",
                        """
                         SELECT e.id,g.title || ' ' || a.name ||
                          CASE WHEN raw_group.artist_id<>g.artist_id THEN ' ' || original.name ELSE '' END || ' ' || e.label,a.name
                         FROM catalog_edition e JOIN catalog_group g ON e.group_id=g.id
                         JOIN album_group raw_group ON raw_group.id=g.id JOIN artist original ON original.id=raw_group.artist_id
                         JOIN catalog_artist a ON a.id=g.artist_id WHERE EXISTS(SELECT 1 FROM track t WHERE t.edition_id=e.id AND t.available=1) ORDER BY e.id
                        """);
                add(
                        db, names, requested,
                        writer,
                        "song",
                        """
                         SELECT t.id,t.title || ' ' || t.artist ||
                          CASE WHEN t.artist<>raw_track.artist THEN ' ' || raw_track.artist ELSE '' END || ' ' || g.title,t.artist
                         FROM catalog_track t JOIN track raw_track ON raw_track.id=t.id JOIN edition e ON e.id=t.edition_id
                         JOIN catalog_group g ON g.id=e.group_id WHERE t.available=1 ORDER BY t.id
                        """);
            }
            return new Index(next, DirectoryReader.open(next));
        } catch (IOException | SQLException | RuntimeException e) {
            next.close();
            throw e;
        }
    }

    private void add(Connection db, ArtistNames.Names names, BooleanSupplier requested,
                     IndexWriter writer, String kind, String sql)
            throws SQLException, IOException {
        try (var statement = db.createStatement()) {
            statement.setFetchSize(500);
            try (var rows = statement.executeQuery(sql)) {
                Document doc = null;
                String previousId = null;
                int count = 0;
                while (rows.next()) {
                    if (count++ % 256 == 0) {
                        try {
                            BackgroundWork.checkpoint(requested);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new SQLException("Search indexing interrupted", e);
                        }
                    }
                    String id = rows.getString(1);
                    if (!id.equals(previousId)) {
                        if (doc != null) writer.addDocument(doc);
                        doc = new Document();
                        doc.add(new StoredField("id", id));
                        doc.add(new StringField("kind", kind, Field.Store.NO));
                        previousId = id;
                    }
                    String text = rows.getString(2);
                    doc.add(new TextField("text", text, Field.Store.NO));
                    String romanized = ArtistNames.romanize(text);
                    if (!romanized.equals(text))
                        doc.add(new TextField("text", romanized, Field.Store.NO));
                    String alias = names.alternate(kind.equals("artist") ? id : null, rows.getString(3));
                    if (!text.contains(alias)) doc.add(new TextField("text", alias, Field.Store.NO));
                }
                if (doc != null) writer.addDocument(doc);
            }
        }
    }

    // The creator builds on its own SQL snapshot. Peers at that revision share the work;
    // older readers keep their matching index even after a catalog edit commits.
    private final class Snapshot implements AutoCloseable {
        final FutureTask<Index> task;
        final long revision;
        int users;
        volatile boolean requested;

        Snapshot(Connection db, long revision, boolean interactive) {
            this.revision = revision;
            task = new FutureTask<>(() -> {
                if (!interactive) return build(db, () -> requested);
                foregroundBuild.acquire();
                try {
                    return build(db, () -> true);
                } finally {
                    foregroundBuild.release();
                }
            });
        }

        DirectoryReader reader() throws SQLException {
            try {
                return task.get().reader();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("Search interrupted", e);
            } catch (ExecutionException e) {
                throw new SQLException("Cannot prepare search index", e.getCause());
            }
        }

        @Override public void close() {
            synchronized (CatalogSearch.this) {
                users--;
                discardIfUnused(this);
            }
        }
    }

    private Snapshot acquire(Connection db, long revision, boolean interactive) throws SQLException {
        Snapshot index;
        boolean create;
        synchronized (this) {
            if (closing) throw new SQLException("Search is stopping");
            index = snapshots.get(revision);
            create = index == null;
            if (create) {
                index = new Snapshot(db, revision, interactive);
                snapshots.put(revision, index);
                if (revision > latest) {
                    var old = snapshots.get(latest);
                    latest = revision;
                    if (old != null) discardIfUnused(old);
                }
            }
            index.users++;
            if (interactive && !index.requested && !index.task.isDone()) {
                index.requested = true;
                // A warmer may be waiting for this very request to finish.
                if (!create) priority.touch();
            }
        }
        if (create) index.task.run();
        return index;
    }

    private void discardIfUnused(Snapshot index) {
        if (index.users != 0) return;
        if (index.task.state() == FutureTask.State.SUCCESS) {
            if (latest == index.revision && !closing) return;
            try {
                index.task.resultNow().close();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        snapshots.remove(index.revision);
        if (closing && snapshots.isEmpty()) analyzer.close();
    }

    @Override
    public void close() {
        closing = true; // Index or JDBC cleanup may consume the shutdown interrupt.
        BackgroundWork.stop(warmer);
        synchronized (this) {
            if (snapshots.isEmpty()) analyzer.close();
            else for (var index : List.copyOf(snapshots.values())) discardIfUnused(index);
        }
    }
}
