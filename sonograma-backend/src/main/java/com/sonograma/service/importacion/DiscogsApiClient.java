package com.sonograma.service.importacion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sonograma.dto.TrackInfo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.io.IOException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;

@Component
@Slf4j
public class DiscogsApiClient {

    public static final String AUTHENTICATION_ERROR_CODE = "DISCOGS_AUTHENTICATION_FAILED";
    public static final String AUTHENTICATION_MESSAGE =
            "Discogs rechazó la autenticación (HTTP 401). Configurá un token válido en el servidor y reintentá la metadata. No es necesario volver a subir el Excel.";

    private static final String USER_AGENT =
            "SonogramaApp/1.0 +https://github.com/sanvieira12/SonogramaProyectoFinal";
    private static final long AUTHENTICATED_MIN_DELAY_MS = 1_100;
    private static final long UNAUTHENTICATED_MIN_DELAY_MS = 2_600;
    private static final int MAX_RETRIES = 5;

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Semaphore concurrency;
    private final ImportSession defaultSession = new ImportSession();
    private final Object throttleLock = new Object();

    @Value("${discogs.api.base-url:https://api.discogs.com}")
    private String baseUrl;

    @Value("${discogs.api.token:}")
    private String discogsToken;

    @Value("${discogs.api.request-delay-ms:350}")
    private long requestDelayMs;

    @Value("${discogs.api.max-retries:3}")
    private int maxRetries;

    private long nextRequestAt;

    @Autowired
    public DiscogsApiClient(ObjectMapper objectMapper) {
        this(objectMapper, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), 1);
    }

    DiscogsApiClient(ObjectMapper objectMapper, HttpClient httpClient, int maxConcurrency) {
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.concurrency = new Semaphore(maxConcurrency);
    }

    public FetchResult fetch(String type, long id) {
        return fetch(defaultSession, type, id);
    }

    public FetchResult fetch(ImportSession session, String type, long id) {
        String key = type.toLowerCase(Locale.ROOT) + ":" + id;
        Object keyLock = session.keyLocks.computeIfAbsent(key, ignored -> new Object());
        try {
            synchronized (keyLock) {
                FetchResult cached = session.cache.get(key);
                if (cached != null) {
                    log.debug("Discogs cache hit {}", key);
                    return cached.withCacheHit();
                }
                FetchResult result = "master".equalsIgnoreCase(type)
                        ? fetchMaster(session, id)
                        : fetchRelease(session, id, null);
                if (result.success()) {
                    session.cache.putIfAbsent(key, result);
                }
                return result;
            }
        } finally {
            session.keyLocks.remove(key, keyLock);
        }
    }

    public ImportSession newSession() {
        return new ImportSession();
    }

    public int cacheSize() {
        return defaultSession.cache.size();
    }

    void clearCache() {
        defaultSession.cache.clear();
    }

    void configureForTest(String apiBaseUrl, String token, long delayMs, int retries) {
        this.baseUrl = apiBaseUrl;
        this.discogsToken = token;
        this.requestDelayMs = delayMs;
        this.maxRetries = retries;
    }

    private FetchResult fetchMaster(ImportSession session, long masterId) {
        HttpResult masterResponse = request(session, "/masters/" + masterId);
        if (!masterResponse.success()) {
            return FetchResult.failure(masterResponse.rateLimited(), masterResponse.retryable(),
                    masterResponse.retryAfterMs(),
                    masterResponse.message());
        }
        try {
            JsonNode master = objectMapper.readTree(masterResponse.body());
            long mainRelease = master.path("main_release").asLong(0);
            if (mainRelease <= 0) {
                return FetchResult.failure(false, 0,
                        "El master " + masterId + " no informa main_release");
            }
            FetchResult release = fetchRelease(session, mainRelease, masterId);
            if (release.success()) {
                session.cache.putIfAbsent("release:" + mainRelease, release);
            }
            return release;
        } catch (Exception ex) {
            return FetchResult.failure(false, 0, "Respuesta inválida de Discogs: " + ex.getMessage());
        }
    }

    private FetchResult fetchRelease(ImportSession session, long releaseId, Long masterId) {
        FetchResult cached = session.cache.get("release:" + releaseId);
        if (cached != null) {
            return masterId == null ? cached.withCacheHit() : cached.withMaster(masterId).withCacheHit();
        }
        HttpResult response = request(session, "/releases/" + releaseId);
        if (!response.success()) {
            return FetchResult.failure(response.rateLimited(), response.retryable(),
                    response.retryAfterMs(), response.message());
        }
        try {
            JsonNode json = objectMapper.readTree(response.body());
            return new FetchResult(
                    true,
                    false,
                    false,
                    0,
                    null,
                    masterId,
                    releaseId,
                    firstArtist(json),
                    text(json, "title"),
                    positiveInt(json, "year"),
                    firstStyleOrGenre(json),
                    firstLabel(json),
                    firstCatalogNumber(json),
                    text(json, "country"),
                    firstText(json.path("styles")),
                    format(json),
                    image(json),
                    null,
                    tracklist(json),
                    tracks(json)
            );
        } catch (Exception ex) {
            return FetchResult.failure(false, 0, "Respuesta inválida de Discogs: " + ex.getMessage());
        }
    }

    private HttpResult request(ImportSession session, String path) {
        if (session.authenticationFailure != null) return session.authenticationFailure;
        HttpResult last = null;
        int retries = Math.min(MAX_RETRIES, Math.max(0, maxRetries));
        for (int attempt = 0; attempt <= retries; attempt++) {
            last = requestOnce(path);
            if (last.message() != null && last.message().contains("HTTP 401")) {
                session.authenticationFailure = last;
                return last;
            }
            if ((!last.rateLimited() && !last.retryable()) || attempt == retries) {
                return last;
            }
            long delay = retryDelay(last.retryAfterMs(), attempt + 1);
            log.warn("Fallo transitorio Discogs en {}. Reintento {}/{} en {} ms",
                    path, attempt + 1, retries, delay);
            sleep(delay);
        }
        return last == null ? HttpResult.failure("No se pudo consultar Discogs") : last;
    }

    private HttpResult requestOnce(String path) {
        boolean acquired = false;
        try {
            concurrency.acquire();
            acquired = true;
            throttle();
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(20))
                    .GET();
            if (discogsToken != null && !discogsToken.isBlank()) {
                request.header("Authorization", "Discogs token=" + discogsToken.trim());
            }
            HttpResponse<String> response = httpClient.send(
                    request.build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            applyRateLimitHeaders(response);
            long retryAfterMs = retryAfterMs(response);
            if (response.statusCode() == 429) {
                return HttpResult.rateLimited(retryAfterMs,
                        "Discogs limitó temporalmente las solicitudes (HTTP 429)");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (response.statusCode() == 401) return HttpResult.failure(AUTHENTICATION_MESSAGE);
                String message = "Discogs devolvió HTTP " + response.statusCode();
                return isRetryableStatus(response.statusCode())
                        ? HttpResult.retryableFailure(retryAfterMs, message)
                        : HttpResult.failure(message);
            }
            return HttpResult.success(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return HttpResult.failure("Consulta a Discogs interrumpida");
        } catch (Exception ex) {
            log.warn("Error consultando Discogs {}: {}", path, ex.getMessage());
            String message = "Error al consultar Discogs: " + ex.getMessage();
            return isRetryableException(ex)
                    ? HttpResult.retryableFailure(0, message)
                    : HttpResult.failure(message);
        } finally {
            if (acquired) {
                concurrency.release();
            }
        }
    }

    private boolean isRetryableStatus(int statusCode) {
        return statusCode >= 500 && statusCode <= 599;
    }

    static boolean isRetryableException(Throwable error) {
        if (error instanceof HttpTimeoutException
                || error instanceof SocketTimeoutException
                || error instanceof ConnectException
                || error instanceof IOException) {
            return true;
        }
        Throwable cause = error == null ? null : error.getCause();
        return cause != null && cause != error && isRetryableException(cause);
    }

    private long retryDelay(long headerDelay, int retryCount) {
        long exponential = 1_000L * (1L << Math.max(0, retryCount - 1));
        return Math.min(30_000, Math.max(headerDelay, exponential));
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void throttle() throws InterruptedException {
        long wait;
        synchronized (throttleLock) {
            long now = System.currentTimeMillis();
            wait = Math.max(0, nextRequestAt - now);
            nextRequestAt = Math.max(now, nextRequestAt) + effectiveRequestDelayMs();
        }
        if (wait > 0) {
            Thread.sleep(wait);
        }
    }

    private long effectiveRequestDelayMs() {
        if (requestDelayMs <= 0) return 0;
        long minimum = discogsToken == null || discogsToken.isBlank()
                ? UNAUTHENTICATED_MIN_DELAY_MS
                : AUTHENTICATED_MIN_DELAY_MS;
        return Math.max(requestDelayMs, minimum) + ThreadLocalRandom.current().nextLong(0, 201);
    }

    private long retryAfterMs(HttpResponse<?> response) {
        Optional<String> retryAfter = response.headers().firstValue("Retry-After");
        if (retryAfter.isPresent()) {
            try {
                return Math.max(1_000, Long.parseLong(retryAfter.get()) * 1_000);
            } catch (NumberFormatException ignored) {
                try {
                    long millis = Duration.between(
                            ZonedDateTime.now(),
                            ZonedDateTime.parse(retryAfter.get(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    ).toMillis();
                    return Math.max(1_000, millis);
                } catch (Exception invalidDate) {
                    // Use exponential fallback.
                }
            }
        }
        Optional<String> remaining = response.headers().firstValue("X-Discogs-Ratelimit-Remaining");
        if (remaining.isPresent()) {
            Optional<Long> remainingValue = parseLong(remaining.get());
            if (remainingValue.isPresent() && remainingValue.get() <= 1) {
                return effectiveRequestDelayMs() * 2;
            }
        }
        return 0;
    }

    private void applyRateLimitHeaders(HttpResponse<?> response) {
        Optional<String> remaining = response.headers().firstValue("X-Discogs-Ratelimit-Remaining");
        Optional<Long> remainingValue = remaining.flatMap(this::parseLong);
        if (remainingValue.isEmpty() || remainingValue.get() > 1) {
            return;
        }
        long resetMs = response.headers().firstValue("X-Discogs-Ratelimit-Reset")
                .flatMap(this::parseLong)
                .map(seconds -> Math.max(1_000, seconds * 1_000))
                .orElse(5_000L);
        synchronized (throttleLock) {
            nextRequestAt = Math.max(nextRequestAt, System.currentTimeMillis() + resetMs);
        }
    }

    private Optional<Long> parseLong(String value) {
        try {
            return Optional.of(Long.parseLong(value.trim()));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private String firstArtist(JsonNode json) {
        JsonNode artists = json.path("artists");
        return artists.isArray() && !artists.isEmpty()
                ? artists.get(0).path("name").asText(null)
                : null;
    }

    private String firstLabel(JsonNode json) {
        JsonNode labels = json.path("labels");
        return labels.isArray() && !labels.isEmpty()
                ? labels.get(0).path("name").asText(null)
                : null;
    }

    private String firstCatalogNumber(JsonNode json) {
        JsonNode labels = json.path("labels");
        return labels.isArray() && !labels.isEmpty()
                ? text(labels.get(0), "catno")
                : null;
    }

    private String firstText(JsonNode array) {
        return array.isArray() && !array.isEmpty() ? array.get(0).asText(null) : null;
    }

    private String firstStyleOrGenre(JsonNode json) {
        String firstStyle = firstText(json.path("styles"));
        return firstStyle == null || firstStyle.isBlank()
                ? firstText(json.path("genres"))
                : firstStyle;
    }

    private String text(JsonNode json, String field) {
        String value = json.path(field).asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private Integer positiveInt(JsonNode json, String field) {
        int value = json.path(field).asInt(0);
        return value > 0 ? value : null;
    }

    private String format(JsonNode json) {
        JsonNode formats = json.path("formats");
        if (!formats.isArray() || formats.isEmpty()) return "VINILO";
        String name = formats.get(0).path("name").asText("").toUpperCase(Locale.ROOT);
        if (name.contains("CD")) return "CD";
        if (name.contains("CASSETTE")) return "CASSETTE";
        return "VINILO";
    }

    private String image(JsonNode json) {
        JsonNode images = json.path("images");
        if (images.isArray()) {
            for (JsonNode image : images) {
                if ("primary".equalsIgnoreCase(image.path("type").asText())) {
                    return firstNonBlank(
                            image.path("uri").asText(null),
                            image.path("resource_url").asText(null)
                    );
                }
            }
            if (!images.isEmpty()) {
                String first = firstNonBlank(
                        images.get(0).path("uri").asText(null),
                        images.get(0).path("resource_url").asText(null)
                );
                if (first != null) return first;
            }
        }
        return firstNonBlank(text(json, "cover_image"), text(json, "thumb"));
    }

    private String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? second : first;
    }

    private String tracklist(JsonNode json) {
        JsonNode tracks = json.path("tracklist");
        if (!tracks.isArray() || tracks.isEmpty()) return null;
        StringBuilder value = new StringBuilder();
        for (JsonNode track : tracks) {
            if (!value.isEmpty()) value.append("\n");
            String position = track.path("position").asText("");
            if (!position.isBlank()) value.append(position).append(". ");
            value.append(track.path("title").asText(""));
        }
        return value.toString();
    }

    private List<TrackInfo> tracks(JsonNode json) {
        List<TrackInfo> result = new ArrayList<>();
        JsonNode sourceTracks = json.path("tracklist");
        JsonNode videos = json.path("videos");

        if (sourceTracks.isArray()) {
            for (JsonNode track : sourceTracks) {
                String title = text(track, "title");
                if (title == null) continue;
                result.add(new TrackInfo(
                    text(track, "position"),
                    title,
                    null,
                    matchingVideoUrl(videos, title)
                ));
            }
        }

        if (videos.isArray()) {
            for (JsonNode video : videos) {
                String uri = text(video, "uri");
                if (uri == null || result.stream().anyMatch(track -> uri.equals(track.youtubeUrl()))) continue;
                result.add(new TrackInfo(null, text(video, "title"), null, uri));
            }
        }
        return result;
    }

    private String matchingVideoUrl(JsonNode videos, String trackTitle) {
        if (!videos.isArray()) return null;
        String normalizedTrack = normalizeTitle(trackTitle);
        for (JsonNode video : videos) {
            String title = text(video, "title");
            String uri = text(video, "uri");
            if (title == null || uri == null) continue;
            String normalizedVideo = normalizeTitle(title);
            if (normalizedVideo.contains(normalizedTrack) || normalizedTrack.contains(normalizedVideo)) {
                return uri;
            }
        }
        return null;
    }

    private String normalizeTitle(String value) {
        return value.toLowerCase(Locale.ROOT)
            .replaceAll("[^\\p{L}\\p{N}]+", " ")
            .trim();
    }

    private record HttpResult(
            boolean success,
            boolean rateLimited,
            boolean retryable,
            long retryAfterMs,
            String body,
            String message
    ) {
        static HttpResult success(String body) {
            return new HttpResult(true, false, false, 0, body, null);
        }

        static HttpResult failure(String message) {
            return new HttpResult(false, false, false, 0, null, message);
        }

        static HttpResult rateLimited(long retryAfterMs, String message) {
            return new HttpResult(false, true, true, retryAfterMs, null, message);
        }

        static HttpResult retryableFailure(long retryAfterMs, String message) {
            return new HttpResult(false, false, true, retryAfterMs, null, message);
        }
    }

    public record FetchResult(
            boolean success,
            boolean rateLimited,
            boolean cacheHit,
            long retryAfterMs,
            String errorMessage,
            Long masterId,
            Long resolvedReleaseId,
            String artist,
            String title,
            Integer year,
            String genre,
            String label,
            String catalogNumber,
            String country,
            String style,
            String format,
            String imageUrl,
            String previewUrl,
            String tracklist,
            List<TrackInfo> tracks,
            boolean retryable
    ) {
        public boolean authenticationFailed() {
            return !success && errorMessage != null && errorMessage.contains("HTTP 401");
        }
        public FetchResult(boolean success, boolean rateLimited, boolean cacheHit, long retryAfterMs,
                           String errorMessage, Long masterId, Long resolvedReleaseId, String artist,
                           String title, Integer year, String genre, String label, String catalogNumber,
                           String country, String style, String format, String imageUrl, String previewUrl,
                           String tracklist, List<TrackInfo> tracks) {
            this(success, rateLimited, cacheHit, retryAfterMs, errorMessage, masterId, resolvedReleaseId,
                    artist, title, year, genre, label, catalogNumber, country, style, format, imageUrl,
                    previewUrl, tracklist, tracks, false);
        }

        static FetchResult failure(boolean rateLimited, long retryAfterMs, String message) {
            return failure(rateLimited, false, retryAfterMs, message);
        }

        static FetchResult failure(boolean rateLimited, boolean retryable,
                                   long retryAfterMs, String message) {
            return new FetchResult(false, rateLimited, false, retryAfterMs, message,
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    List.of(),
                    retryable);
        }

        FetchResult withCacheHit() {
            return new FetchResult(success, rateLimited, true, retryAfterMs, errorMessage,
                    masterId, resolvedReleaseId, artist, title, year, genre, label, catalogNumber,
                    country, style, format, imageUrl, previewUrl, tracklist, tracks, retryable);
        }

        FetchResult withMaster(Long newMasterId) {
            return new FetchResult(success, rateLimited, cacheHit, retryAfterMs, errorMessage,
                    newMasterId, resolvedReleaseId, artist, title, year, genre, label, catalogNumber,
                    country, style, format, imageUrl, previewUrl, tracklist, tracks, retryable);
        }
    }

    public static final class ImportSession {
        // A rejected credential affects the whole import. A new retry gets a fresh session.
        private volatile HttpResult authenticationFailure;
        private final Map<String, FetchResult> cache = new ConcurrentHashMap<>();
        private final Map<String, Object> keyLocks = new ConcurrentHashMap<>();
    }
}
