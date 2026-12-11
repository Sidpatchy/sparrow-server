package com.sidpatchy.sparrow.server;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;

/** Read the public release metadata from a single linked artist page or an explicitly supplied release. */
final class BandcampArtwork {
    record Page(Map<String, String> meta, JsonNode release, Set<URI> releases) {
        String type() { return meta.getOrDefault("og:type", ""); }
        String artist() { return release.path("artist").asText(meta.getOrDefault("og:site_name", "")); }
        String title() { return release.path("current").path("title").asText(
                meta.getOrDefault("og:title", "").replaceFirst(", by .+$", "")); }
        String image() { return meta.getOrDefault("og:image", ""); }
    }

    static Page read(ArtworkHttp.Fetch fetch, URI url) throws IOException, InterruptedException {
        byte[] bytes = fetch.get(url.toString(), 4 * 1024 * 1024);
        var metadata = new LinkedHashMap<String, String>();
        var releases = new LinkedHashSet<URI>();
        var json = new StringBuilder();
        if (bytes != null) new ParserDelegator().parse(
                new StringReader(new String(bytes, StandardCharsets.UTF_8)),
                new HTMLEditorKit.ParserCallback() {
                    private void tag(HTML.Tag tag, MutableAttributeSet attrs) {
                        if (tag == HTML.Tag.META && attrs.getAttribute("property") instanceof String key
                                && attrs.getAttribute(HTML.Attribute.CONTENT) instanceof String value)
                            metadata.putIfAbsent(key, value);
                        if (json.isEmpty() && attrs.getAttribute("data-tralbum") instanceof String value)
                            json.append(value);
                        if (tag != HTML.Tag.A || !(attrs.getAttribute(HTML.Attribute.HREF) instanceof String href))
                            return;
                        if (!href.matches("/(?:album|track)/[a-zA-Z0-9_-]+/?")) return;
                        var release = ArtworkHttp.bandcamp(url.resolve(href).toString(), true);
                        if (release != null) releases.add(release);
                    }

                    @Override public void handleStartTag(HTML.Tag tag, MutableAttributeSet attrs, int position) {
                        tag(tag, attrs);
                    }

                    @Override public void handleSimpleTag(HTML.Tag tag, MutableAttributeSet attrs, int position) {
                        tag(tag, attrs);
                    }
                },
                true);
        var release = json.isEmpty() ? Responses.JSON.createObjectNode() : Responses.JSON.readTree(json.toString());
        return new Page(metadata, release, releases);
    }

    static boolean artwork(String url) {
        var uri = ArtworkHttp.https(url);
        return uri != null && uri.getHost().matches("f[0-9]+\\.bcbits\\.com")
                && uri.getPath().matches("/img/[a-zA-Z0-9_]+\\.(?:jpe?g|png)");
    }
}
