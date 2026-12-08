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

/** Disposable Lucene index of one committed SQL catalog revision, shared between requests. */
final class CatalogSearch implements AutoCloseable {
    private final StandardAnalyzer analyzer = new StandardAnalyzer();
    private ByteBuffersDirectory directory;
    private DirectoryReader reader;
    private long revision = -1;

    record Page(int offset, int count) {}

    synchronized Map<String, ?> search(Connection db, String text, Map<String, Page> pages)
            throws SQLException {
        try {
            long current =
                    ((Number)
                                    Database.one(db, "SELECT revision FROM catalog_state")
                                            .get("revision"))
                            .longValue();
            if (revision != current) rebuild(db, current);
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
                for (int i = offset; i < hits.length; i++) {
                    String id = stored.document(hits[i].doc).get("id");
                    matches.add(
                            switch (kind) {
                                case "artist" -> Catalog.artistSummary(db, id);
                                case "album" -> Catalog.editions(db, "WHERE id=?", id).getFirst();
                                case "song" -> Catalog.songs(db, "WHERE t.id=?", id).getFirst();
                                default -> throw new IllegalArgumentException(kind);
                            });
                }
            }
            return Map.of("searchResult3", result);
        } catch (IOException e) {
            throw new SQLException("Search index unavailable", e);
        }
    }

    private void rebuild(Connection db, long current) throws SQLException, IOException {
        var next = new ByteBuffersDirectory();
        try {
            try (var writer = new IndexWriter(next, new IndexWriterConfig(analyzer))) {
                add(
                        db,
                        writer,
                        "artist",
                        """
                         SELECT i.primary_id,a.name || CASE WHEN a.name<>original.name THEN ' ' || original.name ELSE '' END
                         FROM artist_identity i JOIN catalog_artist a ON a.id=i.id JOIN artist original ON original.id=i.id
                         WHERE EXISTS(SELECT 1 FROM catalog_group g JOIN edition e ON e.group_id=g.id
                         JOIN track t ON t.edition_id=e.id WHERE t.available=1 AND g.artist_id=i.primary_id)
                         ORDER BY i.primary_id,i.id
                        """);
                add(
                        db,
                        writer,
                        "album",
                        """
                         SELECT e.id,g.title || ' ' || a.name ||
                         CASE WHEN raw_group.artist_id<>g.artist_id THEN ' ' || original.name ELSE '' END || ' ' || e.label
                         FROM catalog_edition e JOIN catalog_group g ON e.group_id=g.id
                         JOIN album_group raw_group ON raw_group.id=g.id JOIN artist original ON original.id=raw_group.artist_id
                         JOIN catalog_artist a ON a.id=g.artist_id WHERE EXISTS(SELECT 1 FROM track t WHERE t.edition_id=e.id AND t.available=1) ORDER BY e.id
                        """);
                add(
                        db,
                        writer,
                        "song",
                        """
                         SELECT t.id,t.title || ' ' || t.artist ||
                         CASE WHEN t.artist<>raw_track.artist THEN ' ' || raw_track.artist ELSE '' END || ' ' || g.title
                         FROM catalog_track t JOIN track raw_track ON raw_track.id=t.id JOIN edition e ON e.id=t.edition_id
                         JOIN catalog_group g ON g.id=e.group_id WHERE t.available=1 ORDER BY t.id
                        """);
            }
            var opened = DirectoryReader.open(next);
            closeIndex();
            directory = next;
            reader = opened;
            revision = current;
        } catch (IOException | SQLException | RuntimeException e) {
            next.close();
            throw e;
        }
    }

    private void add(Connection db, IndexWriter writer, String kind, String sql)
            throws SQLException, IOException {
        try (var statement = db.createStatement()) {
            statement.setFetchSize(500);
            try (var rows = statement.executeQuery(sql)) {
                Document doc = null;
                String previousId = null;
                while (rows.next()) {
                    String id = rows.getString(1);
                    if (!id.equals(previousId)) {
                        if (doc != null) writer.addDocument(doc);
                        doc = new Document();
                        doc.add(new StoredField("id", id));
                        doc.add(new StringField("kind", kind, Field.Store.NO));
                        previousId = id;
                    }
                    doc.add(new TextField("text", rows.getString(2), Field.Store.NO));
                }
                if (doc != null) writer.addDocument(doc);
            }
        }
    }

    private void closeIndex() throws IOException {
        if (reader != null) reader.close();
        if (directory != null) directory.close();
    }

    @Override
    public synchronized void close() {
        try {
            closeIndex();
            analyzer.close();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
