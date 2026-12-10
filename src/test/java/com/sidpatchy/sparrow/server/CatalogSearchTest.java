package com.sidpatchy.sparrow.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class CatalogSearchTest {
    @TempDir Path root;
    private static final Map<String, CatalogSearch.Page> PAGES = Map.of(
            "artist", new CatalogSearch.Page(0, 0), "song", new CatalogSearch.Page(0, 0),
            "album", new CatalogSearch.Page(0, 10));

    @Test
    void browsingCanUseAnIndexBeingWarmedWithoutPausingBehindItsOwnPriorityGate() throws Exception {
        var db = new Database(root.resolve("catalog.sqlite"));
        db.write(c -> {
            Database.update(c, "INSERT INTO artist(id,name) VALUES('a','Artist')");
            Database.update(c, "INSERT INTO album_group(id,artist_id,title) VALUES('g','a','Record')");
            Database.update(c, "INSERT INTO edition(id,group_id,folder,label,created) VALUES('e','g','/music','First','today')");
            Database.update(c, """
                    INSERT INTO track(id,edition_id,path,available,title,artist,seconds,disc,position,bytes,suffix,sha256)
                    VALUES('t','e','/music/track',1,'Track','Artist',10,1,1,10,'flac','sha')
                    """);
            return null;
        });
        var building = new CountDownLatch(1);
        var hydrating = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var builds = new AtomicInteger();
        Consumer<String> countBuild = sql -> {
            if (sql.startsWith("SELECT name,musicbrainz_id FROM artist")) {
                builds.incrementAndGet();
                building.countDown();
            }
        };
        try (var search = new CatalogSearch(db); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            db.background.beginInteractive();
            try {
                var warmer = threads.submit(() -> db.background.call(() -> db.read(c -> {
                    search.warm(observe(c, countBuild));
                    return null;
                })));
                assertTrue(building.await(5, TimeUnit.SECONDS));
                var album = threads.submit(() -> db.read(c -> search.search(observe(c, sql -> {
                    countBuild.accept(sql);
                    if (sql.startsWith("SELECT albums.*")) {
                        hydrating.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Timed out in hydration");
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                }), "Record", PAGES)));
                assertTrue(hydrating.await(5, TimeUnit.SECONDS));
                var miss = threads.submit(() -> db.read(c -> search.search(c, "Absent", PAGES)));
                assertNotNull(miss.get(2, TimeUnit.SECONDS));
                assertEquals(1, builds.get());
                release.countDown();
                assertNotNull(album.get(2, TimeUnit.SECONDS));
                warmer.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                db.background.endInteractive();
            }
        }
    }

    private static Connection observe(Connection connection, Consumer<String> preparing) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement")) preparing.accept((String) args[0]);
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
