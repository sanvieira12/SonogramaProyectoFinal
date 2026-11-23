package com.sonograma.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sonograma.dto.TrackInfo;
import com.sonograma.dto.VinylPageData;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class VinylFutureScraperService {

    private static final String DEEJAY_BASE = "https://www.deejay.de";
    private static final String PLAYLIST_ENDPOINT = "/ajaxHelper/fp.php";
    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final Pattern PRODUCT_ID = Pattern.compile("(?:__|/)(\\d+)(?:\\D*$|$)");
    private static final Pattern CATALOG_CODE_IN_URL = Pattern.compile(
        "_([^_/]+)_Vinyl__\\d+(?:\\D*$|$)", Pattern.CASE_INSENSITIVE
    );
    private static final Pattern MP3_URL = Pattern.compile(
        "(?i)(https?:)?(?:\\\\?/\\\\?/|/)?[^\\s\"'<>\\\\]+\\.mp3(?:\\?[^\\s\"'<>\\\\]*)?"
    );
    private static final Pattern TRACK_POSITION = Pattern.compile("(?i)\\b([A-H]\\d{1,2})\\b");
    private static final Pattern TRACK_LEADING_POSITION = Pattern.compile("(?i)^\\s*([A-H]\\d{1,2}|\\d{1,2})\\s*(?:\\||:|-)?\\s*(.*)$");
    private static final Pattern YEAR = Pattern.compile("\\b(19\\d{2}|20\\d{2})\\b");
    private static final Pattern PRICE = Pattern.compile("([0-9]+(?:[.,][0-9]{1,2})?)");

    @Value("${sonograma.vinylfuture.media-python:python3}")
    private String mediaPython = "python3";

    private final ObjectMapper objectMapper;
    private final Map<String, Optional<VinylPageData>> pageCache = new ConcurrentHashMap<>();

    @Value("${sonograma.vinylfuture.timeout-ms:10000}")
    private int timeoutMs;

    @Value("${sonograma.vinylfuture.reader-url-prefix:}")
    private String readerUrlPrefix;

    public Optional<VinylPageData> scrape(String productUrl) {
        if (productUrl == null || productUrl.isBlank()) return Optional.empty();
        Optional<VinylPageData> cached = pageCache.get(productUrl);
        if (cached != null) return cached;
        Optional<VinylPageData> result = scrapeSinCache(productUrl);
        // Supplier outages and temporary HTTP failures must remain retryable.
        result.filter(page -> page.artist() != null).ifPresent(page -> pageCache.put(productUrl, Optional.of(page)));
        return result;
    }

    private Optional<VinylPageData> scrapeSinCache(String productUrl) {
        Optional<VinylPageData> page = fetchBrowserPage(productUrl)
            .or(() -> fetchProduct(productUrl, productUrl, false))
            .or(() -> fetchViaReader(productUrl));
        if (page.isPresent()) return page;

        String alternate = productUrl.contains("://www.vinylfuture.com/")
            ? productUrl.replace("://www.vinylfuture.com/", "://www.deejay.de/")
            : productUrl.replace("://www.deejay.de/", "://www.vinylfuture.com/");
        if (!alternate.equals(productUrl)) {
            page = fetchViaReader(alternate);
            if (page.isPresent()) return page;
        }
        return buildArchivedPageData(productUrl);
    }

    private Optional<VinylPageData> fetchBrowserPage(String productUrl) {
        try {
            Document doc = VinylFuturePageClient.fetch(mediaPython, productUrl);
            return parseProductDocument(doc, productUrl);
        } catch (Exception ex) {
            log.debug("No se pudo leer ficha con cliente compatible: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private Optional<VinylPageData> fetchViaReader(String productUrl) {
        if (readerUrlPrefix == null || readerUrlPrefix.isBlank()) return Optional.empty();
        String readerUrl = readerUrlPrefix.replaceFirst("/+$", "") + "/"
            + productUrl.replaceFirst("^https?://", "");
        return fetchProduct(readerUrl, productUrl, true);
    }

    private Optional<VinylPageData> fetchProduct(String requestUrl, String productUrl, boolean reader) {
        try {
            VinylFutureRequestGate.awaitTurn();
            Connection request = Jsoup.connect(requestUrl)
                .userAgent(USER_AGENT)
                .timeout(reader ? Math.max(timeoutMs, 30_000) : timeoutMs)
                .ignoreContentType(reader);
            if (reader) request.header("X-Respond-With", "html");
            Document doc = request.get();
            return parseProductDocument(doc, productUrl);
        } catch (Exception e) {
            log.debug("Cannot fetch supplier product '{}': {}", productUrl, e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<VinylPageData> parseProductDocument(Document doc, String productUrl) {
            if (doc.selectFirst("article.product-detail, article.single_product, article.product .infos") == null) {
                return Optional.empty();
            }
            String expectedId = extractProductId(productUrl).orElse(null);
            String canonical = meta(doc, "link[rel=canonical]", "href");
            if (expectedId != null && canonical != null
                    && extractProductId(canonical).filter(expectedId::equals).isEmpty()) {
                return Optional.empty();
            }
            doc.setBaseUri(productUrl);
            VinylPageData data = extractPageData(doc, productUrl);
            return data.code() != null && data.artist() != null && data.title() != null
                ? Optional.of(data) : Optional.empty();
    }

    Optional<VinylPageData> buildArchivedPageData(String productUrl) {
        String productId = extractProductId(productUrl).orElse(null);
        if (productId == null) return Optional.empty();

        String code = null;
        Matcher codeMatcher = CATALOG_CODE_IN_URL.matcher(productUrl);
        if (codeMatcher.find()) code = clean(codeMatcher.group(1));

        String coverUrl = buildImageUrl(productId);
        if (!mediaExists(coverUrl)) return Optional.empty();

        List<TrackInfo> tracks = new ArrayList<>();
        int misses = 0;
        for (char suffix = 'a'; suffix <= 'p' && misses < 2; suffix++) {
            String audioUrl = streamBase(productId) + suffix + ".mp3";
            if (mediaExists(audioUrl)) {
                int number = tracks.size() + 1;
                tracks.add(new TrackInfo("T" + number, "Track " + number, audioUrl));
                misses = 0;
            } else {
                misses++;
            }
        }

        return Optional.of(new VinylPageData(
            productUrl, null, null, code, null, null, null, null, null, null,
            null, null, coverUrl, null, tracks
        ));
    }

    boolean mediaExists(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            VinylFutureRequestGate.awaitTurn();
            Connection.Response response = Jsoup.connect(url)
                .method(Connection.Method.HEAD)
                .userAgent(USER_AGENT)
                .timeout(timeoutMs)
                .followRedirects(true)
                .ignoreHttpErrors(true)
                .ignoreContentType(true)
                .execute();
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception ex) {
            return false;
        }
    }

    VinylPageData extractPageData(Document doc, String productUrl) {
        Map<String, String> jsonLd = extractJsonLd(doc);
        Map<String, String> labelled = extractLabelledValues(doc);
        labelled.putAll(extractInfoBlockValues(doc));
        String productId = extractProductId(productUrl).orElse(null);

        List<TrackInfo> tracks = extractTracks(doc, productUrl, productId);
        String image = firstNonBlank(
            meta(doc, "meta[property=og:image]", "content"),
            meta(doc, "meta[itemprop=image]", "content"),
            jsonLd.get("image"),
            productId != null ? buildImageUrl(productId) : null
        );

        String pageTitle = firstNonBlank(
            meta(doc, "meta[property=og:title]", "content"),
            jsonLd.get("name"),
            text(doc, "h1"),
            doc.title()
        );
        String artist = firstNonBlank(
            text(doc, "article.single_product .artist h1"),
            text(doc, "article.product h2.artist"), text(doc, ".artikel h2.artist"),
            labelled.get("artist"), labelled.get("artista"),
            jsonLd.get("artist"), jsonLd.get("byartist"),
            meta(doc, "meta[name=music:musician]", "content"),
            text(doc, "[itemprop=byArtist]"), text(doc, ".artist")
        );
        String title = firstNonBlank(
            text(doc, "article.product-detail .pd-title, article.single_product .title h1"),
            text(doc, "article.product h3.title"), text(doc, ".artikel h3.title"),
            labelled.get("title"), labelled.get("titulo"), labelled.get("album"),
            jsonLd.get("name"), text(doc, "[itemprop=name]"), pageTitle
        );

        return new VinylPageData(
            productUrl,
            clean(artist),
            clean(title),
            clean(firstNonBlank(labelled.get("catalog"), labelled.get("catalogue"), labelled.get("codigo"),
                labelled.get("cat no"), labelled.get("cat. no"), labelled.get("barcode"),
                labelled.get("catalog no"), labelled.get("release no"),
                text(doc, "article.single_product .labelContainer [itemprop=alternateName]"),
                text(doc, "article.product .musiclabel strong"), text(doc, ".musiclabel strong"),
                jsonLd.get("mpn"), jsonLd.get("sku"))),
            clean(firstNonBlank(labelled.get("label"), labelled.get("sello"),
                labelled.get("brand"), labelled.get("provider"),
                text(doc, "article.single_product .labelContainer [itemprop=provider]"),
                text(doc, "article.product .musiclabel a"), text(doc, ".musiclabel a"), text(doc, ".label"))),
            clean(firstNonBlank(tags(doc, "article.product-detail .style-main, article.single_product .style-main"), labelled.get("genre"), labelled.get("genero"),
                jsonLd.get("genre"), text(doc, "[itemprop=genre]"), text(doc, ".genre"))),
            parseYear(firstNonBlank(text(doc, "article.product-detail .infos .date-full"), labelled.get("year"), labelled.get("anio"), labelled.get("released"),
                labelled.get("release"), jsonLd.get("datePublished"))),
            clean(firstNonBlank(labelled.get("country"), labelled.get("pais"), jsonLd.get("country"),
                text(doc, "article.product-detail [itemprop=countryOfOrigin]"))),
            clean(firstNonBlank(labelled.get("format"), labelled.get("formato"),
                text(doc, "article.single_product .product_infos .infos .medium"),
                productFormat(doc))),
            clean(firstNonBlank(labelled.get("condition"), labelled.get("condicion"))),
            clean(firstNonBlank(meta(doc, "meta[property=og:description]", "content"),
                meta(doc, "meta[name=description]", "content"), jsonLd.get("description"),
                labelled.get("description"), labelled.get("descripcion"), labelled.get("notes"), labelled.get("notas"))),
            parsePrice(firstNonBlank(jsonLd.get("price"), labelled.get("price"), labelled.get("precio"))),
            resolveUrl(productUrl, image),
            resolveUrl(productUrl, firstNonBlank(labelled.get("back image"), labelled.get("back cover"))),
            tracks,
            clean(firstNonBlank(tags(doc, "article.product-detail .style-sub, article.single_product .style-sub"),
                labelled.get("style"), labelled.get("estilo")))
        );
    }

    private String productFormat(Document doc) {
        String format = text(doc, ".infos .medium");
        return "excl".equalsIgnoreCase(format) ? null : format;
    }

    private String tags(Document doc, String selector) {
        return doc.select(selector).stream().map(Element::text).filter(value -> !value.isBlank())
            .distinct().collect(java.util.stream.Collectors.joining(", "));
    }

    private List<TrackInfo> extractTracks(Document doc, String productUrl, String productId) {
        Map<String, TrackInfo> tracks = new LinkedHashMap<>();

        if (productId != null) {
            for (TrackInfo track : fetchPlaylistTracks(productUrl, productId)) {
                if (track.mp3Url() != null && !track.mp3Url().isBlank()) {
                    tracks.merge(track.mp3Url(), track, this::preferDetailedTrack);
                }
            }
        }

        for (Element element : doc.select(
            "audio[src], source[src], a[href], [data-src], [data-audio], [data-mp3], [data-preview], [data-url]"
        )) {
            for (String attr : List.of("src", "href", "data-src", "data-audio", "data-mp3", "data-preview", "data-url")) {
                addTrack(tracks, productUrl, element.attr(attr), positionOf(element), nameOf(element));
            }
        }

        Matcher matcher = MP3_URL.matcher(doc.html().replace("\\/", "/"));
        while (matcher.find()) {
            String raw = matcher.group();
            addTrack(tracks, productUrl, raw, null, null);
        }

        if (productId != null && tracks.isEmpty()) {
            String prefix = "playTrack_" + productId + "_";
            String streamBase = streamBase(productId);
            for (Element anchor : doc.select("a[id^=" + prefix + "]")) {
                String suffix = anchor.id().substring(prefix.length());
                addTrack(tracks, productUrl, streamBase + suffix + ".mp3", positionOf(anchor), nameOf(anchor));
            }
        }

        return new ArrayList<>(tracks.values());
    }

    private List<TrackInfo> fetchPlaylistTracks(String productUrl, String productId) {
        String playlist = fetchPlaylistData(productUrl, productId);
        if (playlist == null || playlist.isBlank()) {
            return List.of();
        }
        String[] parts = playlist.split("~");
        if (parts.length < 8) {
            return List.of();
        }
        List<TrackInfo> tracks = new ArrayList<>();
        String streamBase = streamBase(productId);
        for (int index = 7; index < parts.length; index++) {
            String entry = parts[index];
            int firstSlash = entry.indexOf('\\');
            int secondSlash = firstSlash < 0 ? -1 : entry.indexOf('\\', firstSlash + 1);
            if (firstSlash <= 0 || secondSlash <= firstSlash + 1) {
                continue;
            }
            String suffix = entry.substring(0, firstSlash).strip();
            String display = clean(entry.substring(secondSlash + 1));
            String position = null;
            String name = display;
            if (display != null) {
                Matcher matcher = TRACK_LEADING_POSITION.matcher(display);
                if (matcher.matches()) {
                    position = clean(matcher.group(1));
                    name = clean(matcher.group(2));
                }
            }
            tracks.add(new TrackInfo(position, name, streamBase + suffix + ".mp3"));
        }
        return tracks;
    }

    String fetchPlaylistData(String productUrl, String productId) {
        try {
            return Jsoup.connect(resolveUrl(productUrl, PLAYLIST_ENDPOINT) + "?t=" + productId + "&s=a")
                .userAgent(USER_AGENT)
                .timeout(timeoutMs)
                .ignoreContentType(true)
                .referrer(productUrl)
                .execute()
                .body();
        } catch (Exception ex) {
            log.debug("Playlist AJAX no disponible para '{}': {}", productUrl, ex.getMessage());
            return null;
        }
    }

    private void addTrack(Map<String, TrackInfo> tracks, String pageUrl, String rawUrl,
                          String position, String name) {
        if (rawUrl == null || rawUrl.isBlank() || !rawUrl.toLowerCase(Locale.ROOT).contains(".mp3")) return;
        String resolved = resolveUrl(pageUrl, rawUrl.replace("\\/", "/").replace("&amp;", "&"));
        if (resolved == null) return;
        tracks.merge(resolved, new TrackInfo(clean(position), clean(name), resolved), this::preferDetailedTrack);
    }

    private TrackInfo preferDetailedTrack(TrackInfo current, TrackInfo candidate) {
        return new TrackInfo(
            firstNonBlank(current.label(), candidate.label()),
            firstNonBlank(current.name(), candidate.name()),
            current.mp3Url(),
            firstNonBlank(current.youtubeUrl(), candidate.youtubeUrl())
        );
    }

    private String positionOf(Element element) {
        String explicit = firstNonBlank(element.attr("data-position"), element.attr("data-track"),
            element.selectFirst(".position") != null ? element.selectFirst(".position").text() : null,
            element.selectFirst("b") != null ? element.selectFirst("b").text() : null);
        String candidate = firstNonBlank(explicit, element.text());
        Matcher matcher = TRACK_POSITION.matcher(candidate == null ? "" : candidate);
        return matcher.find() ? matcher.group(1).toUpperCase(Locale.ROOT) : clean(explicit);
    }

    private String nameOf(Element element) {
        Element name = element.selectFirst(".trackname, .track-name, .track-title, [itemprop=name]");
        String value = name != null ? name.text() : element.attr("data-title");
        if (value == null || value.isBlank()) {
            value = element.ownText();
        }
        String position = positionOf(element);
        return position == null ? clean(value) : clean(value.replaceFirst("(?i)^\\s*" + Pattern.quote(position), ""));
    }

    private Map<String, String> extractLabelledValues(Document doc) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Element row : doc.select("tr")) {
            List<Element> cells = row.select("th,td");
            if (cells.size() >= 2) putLabel(values, cells.get(0).text(), cells.get(1).text());
        }
        for (Element dt : doc.select("dt")) {
            Element dd = dt.nextElementSibling();
            if (dd != null && "dd".equals(dd.tagName())) putLabel(values, dt.text(), dd.text());
        }
        for (Element element : doc.select("[data-label]")) {
            putLabel(values, element.attr("data-label"), element.text());
        }
        return values;
    }

    private Map<String, String> extractInfoBlockValues(Document doc) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Element element : doc.select(
            "article.single_product .product_infos .infos span, " +
                "article.single_product .product_infos .infos div, " +
                "article.product .infos span, article.product .infos div, .infos span, .infos div"
        )) {
            String text = element.text();
            if (text == null || !text.contains(":")) {
                continue;
            }
            String[] parts = text.split(":", 2);
            if (parts.length == 2) {
                putLabel(values, parts[0], parts[1]);
            }
        }
        return values;
    }

    private void putLabel(Map<String, String> values, String label, String value) {
        if (label == null || value == null || value.isBlank()) return;
        values.putIfAbsent(normalizeLabel(label), value.strip());
    }

    private String normalizeLabel(String label) {
        return label.toLowerCase(Locale.ROOT).replace(":", "").strip();
    }

    private Map<String, String> extractJsonLd(Document doc) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Element script : doc.select("script[type=application/ld+json]")) {
            try {
                collectJsonLd(objectMapper.readTree(script.data()), values);
            } catch (Exception ignored) {
                log.debug("Invalid JSON-LD ignored");
            }
        }
        return values;
    }

    private void collectJsonLd(JsonNode node, Map<String, String> values) {
        if (node == null) return;
        if (node.isArray()) {
            node.forEach(child -> collectJsonLd(child, values));
            return;
        }
        if (!node.isObject()) return;
        copyText(node, values, "name", "description", "sku", "mpn", "datePublished", "price", "genre", "country", "brand");
        JsonNode artist = node.get("byArtist");
        if (artist != null) {
            if (artist.isTextual()) {
                values.putIfAbsent("byartist", artist.asText());
            } else if (artist.has("name")) {
                values.putIfAbsent("byartist", artist.get("name").asText());
            }
        }
        JsonNode image = node.get("image");
        if (image != null) {
            if (image.isTextual()) values.putIfAbsent("image", image.asText());
            else if (image.isArray() && !image.isEmpty()) values.putIfAbsent("image", image.get(0).asText());
            else if (image.has("url")) values.putIfAbsent("image", image.get("url").asText());
        }
        if (node.has("offers")) collectJsonLd(node.get("offers"), values);
        if (node.has("@graph")) collectJsonLd(node.get("@graph"), values);
    }

    private void copyText(JsonNode node, Map<String, String> values, String... keys) {
        for (String key : keys) {
            JsonNode value = node.get(key);
            if (value != null && value.isValueNode() && !value.asText().isBlank()) {
                values.putIfAbsent(key, value.asText());
            }
        }
    }

    private Optional<String> extractProductId(String productUrl) {
        Matcher matcher = PRODUCT_ID.matcher(productUrl);
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    private String buildImageUrl(String id) {
        if (id.length() < 2) return null;
        return DEEJAY_BASE + "/images/xl/" + id.charAt(id.length() - 2) + "/"
            + id.charAt(id.length() - 1) + "/" + id + ".jpg";
    }

    private String streamBase(String id) {
        return DEEJAY_BASE + "/streamit/" + id.charAt(id.length() - 2) + "/"
            + id.charAt(id.length() - 1) + "/" + id;
    }

    private String resolveUrl(String pageUrl, String value) {
        if (value == null || value.isBlank() || value.startsWith("data:")) return value;
        try {
            if (value.startsWith("//")) return URI.create(pageUrl).getScheme() + ":" + value;
            return URI.create(pageUrl).resolve(value).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private String meta(Document doc, String selector, String attr) {
        Element element = doc.selectFirst(selector);
        return element != null ? element.attr(attr) : null;
    }

    private String text(Document doc, String selector) {
        Element element = doc.selectFirst(selector);
        return element != null ? element.text() : null;
    }

    private Integer parseYear(String value) {
        if (value == null) return null;
        Matcher matcher = YEAR.matcher(value);
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    private BigDecimal parsePrice(String value) {
        if (value == null) return null;
        Matcher matcher = PRICE.matcher(value.replace(" ", ""));
        if (!matcher.find()) return null;
        try {
            return new BigDecimal(matcher.group(1).replace(",", "."));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }
}
