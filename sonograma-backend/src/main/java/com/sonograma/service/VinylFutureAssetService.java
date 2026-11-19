package com.sonograma.service;

import com.sonograma.dto.InvoiceItem;
import com.sonograma.dto.TrackInfo;
import com.sonograma.dto.VinylPageData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.springframework.web.util.UriUtils;

@Slf4j
@Service
public class VinylFutureAssetService {

    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final int TIMEOUT_MS = 30_000;
    private static final int MAX_IMAGE_SIZE = 10 * 1024 * 1024;
    private static final int MAX_AUDIO_SIZE = 30 * 1024 * 1024;
    private static final int MAX_DOWNLOAD_ATTEMPTS = 3;
    private static final String PUBLIC_PREFIX = "/api/importar/vinylfuture/media/";

    private final Path mediaDirectory;
    @Value("${sonograma.vinylfuture.media-python:python3}")
    private String mediaPython = "python3";
    private volatile Path browserDownloadScript;
    private volatile boolean supplierBrowserClientRequired;

    public VinylFutureAssetService(
            @Value("${sonograma.vinylfuture.media-directory:./data/vinylfuture-media}") String directory) {
        this.mediaDirectory = Path.of(directory).toAbsolutePath().normalize();
    }

    public VinylPageData storeAssets(InvoiceItem item, VinylPageData page) {
        AssetStoreResult result = storeAssetsWithResult(item, page);
        return result == null ? null : result.page();
    }

    public AssetStoreResult storeAssetsWithResult(InvoiceItem item, VinylPageData page) {
        if (page == null) return null;

        String folder = discFolder(item, page);
        String coverFilename = folder + "/cover." + extensionFromUrl(page.frontImageUrl(), "jpg");
        StoredAsset coverAsset = store(
            page.frontImageUrl(),
            coverFilename,
            MAX_IMAGE_SIZE,
            "image/*"
        );
        String coverUrl = coverAsset.publicUrl();
        int coversDownloaded = coverAsset.downloaded() ? 1 : 0;
        int failedMediaDownloads = coverAsset.failed() ? 1 : 0;
        int mp3Downloaded = 0;

        List<TrackInfo> tracks = new ArrayList<>();
        List<TrackInfo> sourceTracks = page.tracks() == null ? List.of() : page.tracks();
        for (int i = 0; i < sourceTracks.size(); i++) {
            TrackInfo track = sourceTracks.get(i);
            String audioUrl = track.mp3Url();
            if (audioUrl != null && !audioUrl.isBlank()) {
                String position = firstNonBlank(track.label(), String.format("%02d", i + 1));
                String trackName = firstNonBlank(track.name(), "Track " + position);
                String filename = folder + "/" + sanitize(position, 12)
                    + " - " + sanitize(trackName, 80) + ".mp3";
                StoredAsset audioAsset = store(track.mp3Url(), filename, MAX_AUDIO_SIZE, "audio/mpeg,*/*");
                audioUrl = audioAsset.publicUrl();
                if (audioAsset.downloaded()) {
                    mp3Downloaded++;
                }
                if (audioAsset.failed()) {
                    failedMediaDownloads++;
                }
            }
            tracks.add(new TrackInfo(track.label(), track.name(), audioUrl, track.youtubeUrl()));
        }

        VinylPageData storedPage = new VinylPageData(
            page.sourceUrl(),
            page.artist(),
            page.title(),
            page.code(),
            page.label(),
            page.genre(),
            page.year(),
            page.country(),
            page.format(),
            page.condition(),
            page.description(),
            page.purchasePrice(),
            coverUrl,
            page.backImageUrl(),
            tracks,
            page.style()
        );
        return new AssetStoreResult(storedPage, coversDownloaded, mp3Downloaded, failedMediaDownloads);
    }

    public Resource load(String filename) throws IOException {
        Path file = safeFile(decodePath(filename));
        if (!Files.isRegularFile(file)) {
            throw new IOException("Asset VinylFuture no encontrado");
        }
        return new UrlResource(file.toUri());
    }

    public String contentType(String filename) {
        try {
            String detected = Files.probeContentType(safeFile(decodePath(filename)));
            if (detected != null) return detected;
        } catch (IOException ignored) {
        }
        return filename.toLowerCase(Locale.ROOT).endsWith(".mp3") ? "audio/mpeg" : "image/jpeg";
    }

    public Path localPath(String urlOrPath) {
        if (urlOrPath == null || urlOrPath.isBlank()) return null;
        int index = urlOrPath.indexOf(PUBLIC_PREFIX);
        if (index < 0) return null;
        try {
            return safeFile(decodePath(urlOrPath.substring(index + PUBLIC_PREFIX.length())));
        } catch (IOException ex) {
            return null;
        }
    }

    public String relativePath(String urlOrPath) {
        Path localPath = localPath(urlOrPath);
        if (localPath == null) return null;
        return mediaDirectory.relativize(localPath).toString().replace('\\', '/');
    }

    public int clearStoredAssets() {
        if (!Files.exists(mediaDirectory)) {
            return 0;
        }
        try (var paths = Files.walk(mediaDirectory)) {
            List<Path> toDelete = paths
                .sorted(Comparator.reverseOrder())
                .toList();
            int deletedFiles = 0;
            for (Path path : toDelete) {
                if (path.equals(mediaDirectory)) {
                    continue;
                }
                if (Files.isRegularFile(path)) {
                    deletedFiles++;
                }
                Files.deleteIfExists(path);
            }
            return deletedFiles;
        } catch (IOException ex) {
            throw new IllegalStateException("No se pudieron limpiar los assets VinylFuture", ex);
        }
    }

    private StoredAsset store(String sourceUrl, String filename, int maxSize, String accept) {
        if (sourceUrl == null || sourceUrl.isBlank()) {
            return StoredAsset.missing(sourceUrl);
        }
        if (localPath(sourceUrl) != null) {
            return StoredAsset.success(sourceUrl, sourceUrl, false);
        }
        Path target = null;
        try {
            Files.createDirectories(mediaDirectory);
            target = safeFile(filename);
            if (Files.isRegularFile(target) && Files.size(target) > 0) {
                return StoredAsset.success(sourceUrl, publicUrl(target), false);
            }

            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(mediaDirectory, "vinylfuture-", ".download");
            try {
                downloadToWithRetries(sourceUrl, temporary, maxSize, accept);
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            log.info("Asset VinylFuture guardado: {} -> {}", sourceUrl, target);
            return StoredAsset.success(sourceUrl, publicUrl(target), true);
        } catch (Exception ex) {
            Integer status = ex instanceof AssetDownloadException downloadException
                ? downloadException.httpStatus()
                : null;
            log.warn(
                "VinylFuture asset download failed sourceUrl='{}', targetPath='{}', httpStatus={}, error='{}'",
                sourceUrl,
                target,
                status,
                ex.getMessage()
            );
            return StoredAsset.failure(sourceUrl);
        }
    }

    private void downloadToWithRetries(String sourceUrl, Path target, int maxSize, String accept)
            throws IOException {
        if (supplierBrowserClientRequired && isSupplierMedia(sourceUrl)) {
            downloadWithBrowserClient(sourceUrl, target, maxSize, accept);
            return;
        }
        IOException lastError = null;
        for (int attempt = 1; attempt <= MAX_DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                downloadTo(sourceUrl, target, maxSize, accept);
                if (attempt > 1) {
                    log.info("Asset VinylFuture recuperado en reintento {}/{}: {}",
                        attempt, MAX_DOWNLOAD_ATTEMPTS, sourceUrl);
                }
                return;
            } catch (IOException ex) {
                lastError = ex;
                if (ex instanceof AssetDownloadException failure
                        && Integer.valueOf(403).equals(failure.httpStatus())) {
                    if (isSupplierMedia(sourceUrl)) {
                        supplierBrowserClientRequired = true;
                        downloadWithBrowserClient(sourceUrl, target, maxSize, accept);
                        return;
                    }
                    throw ex;
                }
                if (attempt >= MAX_DOWNLOAD_ATTEMPTS) {
                    break;
                }
                log.warn("Reintento asset VinylFuture {}/{} para '{}': {}",
                    attempt + 1, MAX_DOWNLOAD_ATTEMPTS, sourceUrl, ex.getMessage());
                sleepBeforeRetry(attempt);
            }
        }
        throw lastError;
    }

    boolean isSupplierMedia(String url) {
        try {
            URI uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme())
                && List.of("www.deejay.de", "www.vinylfuture.com").contains(uri.getHost())
                && uri.getPort() == -1 && uri.getUserInfo() == null
                && (uri.getPath().startsWith("/images/") || uri.getPath().startsWith("/streamit/"));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private synchronized Path browserDownloadScript() throws IOException {
        if (browserDownloadScript == null) {
            Path script = Files.createTempFile("sonograma-media-", ".py");
            try (InputStream input = getClass().getResourceAsStream("/media/download_supplier_media.py")) {
                if (input == null) throw new IOException("Falta el cliente de descarga multimedia");
                Files.copy(input, script, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                Files.deleteIfExists(script);
                throw ex;
            }
            script.toFile().deleteOnExit();
            browserDownloadScript = script;
        }
        return browserDownloadScript;
    }

    void downloadWithBrowserClient(String url, Path target, int maxSize, String accept)
            throws IOException {
        VinylFutureRequestGate.awaitTurn();
        Process process = new ProcessBuilder(mediaPython, browserDownloadScript().toString(),
            url, target.toString(), Integer.toString(maxSize), accept)
            .redirectErrorStream(true).start();
        try {
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Tiempo agotado en cliente multimedia compatible con Chrome");
            }
            String result = new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).strip();
            if (process.exitValue() != 0) {
                throw new IOException("Cliente multimedia: " + result);
            }
            if (Files.size(target) > maxSize) throw new IOException("Asset supera el límite permitido");
            validateDownloadedAsset(target, accept);
            log.info("Asset VinylFuture recuperado con cliente compatible con Chrome: {}", url);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Descarga multimedia interrumpida", ex);
        }
    }

    private void downloadTo(String sourceUrl, Path target, int maxSize, String accept) throws IOException {
        VinylFutureRequestGate.awaitTurn();
        HttpURLConnection connection = (HttpURLConnection) URI.create(sourceUrl).toURL().openConnection();
        try {
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setRequestProperty("Accept", accept);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new AssetDownloadException("HTTP " + status, status);
            }
            String contentType = connection.getContentType();
            validateContentType(contentType, accept);
            long contentLength = connection.getContentLengthLong();
            if (contentLength > maxSize) {
                throw new IOException("asset supera el límite de " + maxSize + " bytes");
            }
            try (InputStream input = new BufferedInputStream(connection.getInputStream());
                 OutputStream output = new BufferedOutputStream(Files.newOutputStream(
                     target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING))) {
                byte[] buffer = new byte[16 * 1024];
                long total = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    total += read;
                    if (total > maxSize) {
                        throw new IOException("asset supera el límite de " + maxSize + " bytes");
                    }
                    output.write(buffer, 0, read);
                }
            }
            validateDownloadedAsset(target, accept);
        } finally {
            connection.disconnect();
        }
    }

    private void validateContentType(String contentType, String accept) throws IOException {
        String normalized = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (accept.startsWith("image/")) {
            if (!normalized.startsWith("image/")) {
                throw new IOException("content-type de imagen inválido: " + contentType);
            }
            return;
        }
        if (!normalized.startsWith("audio/mpeg") && !normalized.startsWith("audio/mp3") && !normalized.startsWith("audio/")) {
            throw new IOException("content-type de audio inválido: " + contentType);
        }
    }

    private void validateDownloadedAsset(Path target, String accept) throws IOException {
        if (accept.startsWith("image/")) {
            try (InputStream input = new BufferedInputStream(Files.newInputStream(target))) {
                BufferedImage image = ImageIO.read(input);
                if (image == null) {
                    throw new IOException("imagen inválida o no soportada");
                }
            }
            return;
        }
        if (!isLikelyMp3(target)) {
            throw new IOException("audio descargado no es MP3 compatible");
        }
    }

    private boolean isLikelyMp3(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) < 3) {
            return false;
        }
        byte[] header = new byte[10];
        try (InputStream input = new BufferedInputStream(Files.newInputStream(file))) {
            int read = input.read(header);
            if (read < 3) {
                return false;
            }
        }
        if (header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
            return true;
        }
        int first = header[0] & 0xFF;
        int second = header[1] & 0xFF;
        return first == 0xFF && (second & 0xE0) == 0xE0;
    }

    private Path safeFile(String filename) throws IOException {
        Path file = mediaDirectory.resolve(filename).normalize();
        if (!file.startsWith(mediaDirectory)) {
            throw new IOException("Nombre de asset inválido");
        }
        return file;
    }

    private String publicUrl(Path file) {
        String relative = mediaDirectory.relativize(file).toString().replace('\\', '/');
        return PUBLIC_PREFIX + UriUtils.encodePath(relative, StandardCharsets.UTF_8);
    }

    private String discFolder(InvoiceItem item, VinylPageData page) {
        String code = firstNonBlank(page.code(), item.codigoCatalogo(), "sin-codigo");
        String artist = firstNonBlank(page.artist(), item.artista(), "sin-artista");
        String album = firstNonBlank(page.title(), item.album(), "sin-album");
        return sanitize(code, 50) + " - " + sanitize(artist, 70) + " - " + sanitize(album, 90);
    }

    private String extensionFromUrl(String url, String fallback) {
        if (url == null) return fallback;
        String path = url.split("\\?", 2)[0].toLowerCase(Locale.ROOT);
        if (path.endsWith(".jpeg")) return "jpg";
        for (String extension : List.of("jpeg", "jpg", "png", "webp", "gif")) {
            if (path.endsWith("." + extension)) return extension;
        }
        return fallback;
    }

    private String sanitize(String value, int maxLength) {
        String fallback = value == null || value.isBlank() ? "sin-datos" : value;
        String sanitized = fallback.replaceAll("[/\\\\:*?\"<>|]", "_")
            .replaceAll("\\p{Cntrl}", "")
            .replaceAll("\\s+", " ")
            .strip();
        if (sanitized.isBlank()) sanitized = "sin-datos";
        return sanitized.length() > maxLength ? sanitized.substring(0, maxLength).strip() : sanitized;
    }

    private String decodePath(String value) {
        try {
            return UriUtils.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return value;
        }
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private void sleepBeforeRetry(int attempt) throws IOException {
        try {
            Thread.sleep(500L * attempt);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("descarga interrumpida", ex);
        }
    }

    public record AssetStoreResult(
        VinylPageData page,
        int coversDownloaded,
        int mp3Downloaded,
        int failedMediaDownloads
    ) {}

    private record StoredAsset(
        String sourceUrl,
        String publicUrl,
        boolean downloaded,
        boolean failed
    ) {
        static StoredAsset success(String sourceUrl, String publicUrl, boolean downloaded) {
            return new StoredAsset(sourceUrl, publicUrl, downloaded, false);
        }

        static StoredAsset missing(String sourceUrl) {
            return new StoredAsset(sourceUrl, null, false, false);
        }

        static StoredAsset failure(String sourceUrl) {
            return new StoredAsset(sourceUrl, null, false, true);
        }
    }

    private static class AssetDownloadException extends IOException {
        private final Integer httpStatus;

        AssetDownloadException(String message, Integer httpStatus) {
            super(message);
            this.httpStatus = httpStatus;
        }

        Integer httpStatus() {
            return httpStatus;
        }
    }
}
