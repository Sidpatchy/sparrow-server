package com.sidpatchy.sparrow.server;

import io.javalin.http.Context;

import java.io.IOException;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Firefox's system media controls fetch artwork without the player's cookies or headers. */
final class MediaArtwork {
    private static final long LIFETIME = TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_TICKETS = 4096;
    private static final int SIZE = 320;

    private record Ticket(String artworkId, long issuedAt) {}

    private final LinkedHashMap<String, Ticket> tickets = new LinkedHashMap<>();

    synchronized String issue(String artworkId) {
        if (artworkId.isBlank() || artworkId.length() > 256)
            throw new Server.ApiError(10, "Invalid artwork ID");
        long now = System.nanoTime();
        while (!tickets.isEmpty() &&
                (tickets.size() >= MAX_TICKETS || now - tickets.firstEntry().getValue().issuedAt() >= LIFETIME))
            tickets.pollFirstEntry();
        String token = UUID.randomUUID().toString();
        tickets.put(token, new Ticket(artworkId, now));
        return token;
    }

    private synchronized Ticket ticket(String token) {
        Ticket ticket = tickets.get(token);
        if (ticket != null && System.nanoTime() - ticket.issuedAt() >= LIFETIME) {
            tickets.remove(token);
            return null;
        }
        return ticket;
    }

    void serve(Database db, ArtworkVariants artwork, Context ctx) throws SQLException, IOException {
        ctx.header("Cache-Control", "private, no-store").header("X-Content-Type-Options", "nosniff");
        Ticket ticket = ticket(ctx.pathParam("token"));
        if (ticket == null) {
            ctx.status(404);
            return;
        }
        try {
            var cover = artwork.get(db, ticket.artworkId(), SIZE).art();
            ctx.contentType(cover.mime()).result(cover.bytes());
        } catch (Database.Missing e) {
            ctx.status(404);
        }
    }
}
