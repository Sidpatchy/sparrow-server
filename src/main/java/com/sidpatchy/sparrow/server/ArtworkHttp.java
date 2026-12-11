package com.sidpatchy.sparrow.server;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Locale;

import javax.net.ssl.SSLHandshakeException;

/** Bounded public artwork requests. Validate every redirect, including redirects from image CDNs. */
final class ArtworkHttp {
    @FunctionalInterface
    interface Fetch {
        byte[] get(String url, int limit) throws IOException, InterruptedException;
    }

    private static long nextAudioDbRequest;
    private final String userAgent;

    ArtworkHttp(String userAgent) {
        this.userAgent = userAgent;
    }

    static URI https(String text) {
        try {
            if (text == null || text.isBlank() || text.length() > 2048) return null;
            // Several upstreams still publish http image URLs for their HTTPS origins.
            var uri = URI.create(text.replaceFirst("(?i)^http:", "https:"));
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getFragment() != null
                    || uri.getPort() != -1 && uri.getPort() != 443) return null;
            return uri;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static URI bandcamp(String text, boolean release) {
        var uri = https(text);
        if (uri == null || uri.getPort() != -1
                || !uri.getHost().toLowerCase(Locale.ROOT).matches("[a-z0-9-]+\\.bandcamp\\.com")) return null;
        String path = uri.getRawPath();
        if (release ? !path.matches("/(?:album|track)/[a-zA-Z0-9_-]+/?")
                : !path.matches("/?(?:music/?)?")) return null;
        // Shared links can include referrals; never send or store them.
        return URI.create("https://" + uri.getHost().toLowerCase(Locale.ROOT) + path.replaceFirst("/$", ""));
    }

    static boolean imageUrl(String text) {
        var uri = https(text);
        if (uri == null) return false;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return family(host) != null && !host.endsWith(".bandcamp.com")
                && !host.equals("api.deezer.com") && !host.equals("open.spotify.com")
                && !host.equals("www.theaudiodb.com") && !host.equals("webservice.fanart.tv");
    }

    private static String family(String host) {
        if (host.equals("coverartarchive.org") || host.equals("archive.org") || host.endsWith(".archive.org"))
            return "archive";
        if (host.equals("commons.wikimedia.org") || host.equals("upload.wikimedia.org")) return "commons";
        if (host.equals("api.deezer.com") || host.endsWith(".dzcdn.net")) return "deezer";
        if (host.endsWith(".fanart.tv")) return "fanart";
        if (host.equals("open.spotify.com") || host.equals("i.scdn.co") || host.endsWith(".spotifycdn.com"))
            return "spotify";
        if (host.equals("www.theaudiodb.com") || host.equals("r2.theaudiodb.com")
                || host.equals("theaudiodb.com")) return "audiodb";
        if (host.matches("[a-z0-9-]+\\.bandcamp\\.com") || host.matches("f[0-9]+\\.bcbits\\.com"))
            return host;
        return null;
    }

    byte[] fetch(String text, int limit) throws IOException, InterruptedException {
        var start = https(text);
        String provider = start == null ? null : family(start.getHost().toLowerCase(Locale.ROOT));
        if (provider == null) throw new IOException("Artwork address is not supported");
        for (int attempt = 0; ; attempt++) {
            try {
                return request(start, provider, limit);
            } catch (Retryable | SocketException | SocketTimeoutException | SSLHandshakeException e) {
                if (attempt != 0) throw e;
                Thread.sleep(400);
            }
        }
    }

    private byte[] request(URI start, String provider, int limit) throws IOException, InterruptedException {
        URI uri = start;
        for (int redirects = 0; redirects <= 4; redirects++) {
            if (provider.equals("audiodb") && uri.getRawPath().startsWith("/api/")) paceAudioDb();
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var connection = (HttpURLConnection) uri.toURL().openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(6500);
                connection.setRequestProperty("User-Agent", userAgent);
                int status = connection.getResponseCode();
                if (status == 404) return null;
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    URI next;
                    try {
                        next = location == null ? null : https(uri.resolve(location).toString());
                    } catch (IllegalArgumentException e) {
                        next = null;
                    }
                    if (next == null || !provider.equals(family(next.getHost().toLowerCase(Locale.ROOT))))
                        throw new IOException("Artwork redirect is not supported");
                    uri = next;
                    continue;
                }
                if (status == 502 || status == 503 || status == 504) throw new Retryable(status);
                if (status != 200) throw new IOException("Provider returned HTTP " + status);
                if (connection.getContentLengthLong() > limit) throw new IOException("Provider response too large");
                try (var stream = connection.getInputStream()) {
                    var bytes = stream.readNBytes(limit + 1);
                    if (bytes.length > limit) throw new IOException("Provider response too large");
                    return bytes;
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many artwork redirects");
    }

    private static void paceAudioDb() throws InterruptedException {
        long delay;
        synchronized (ArtworkHttp.class) {
            long now = System.nanoTime() / 1_000_000;
            delay = Math.max(0, nextAudioDbRequest - now);
            nextAudioDbRequest = now + delay + 2100;
        }
        if (delay > 0) Thread.sleep(delay);
    }

    private static final class Retryable extends IOException {
        Retryable(int status) { super("Provider returned HTTP " + status); }
    }
}
