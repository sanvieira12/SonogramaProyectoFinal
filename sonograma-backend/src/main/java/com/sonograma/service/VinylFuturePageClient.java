package com.sonograma.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

/** Public HTML only; no profiles, credentials or cross-provider redirects. */
final class VinylFuturePageClient {
    private static Path script;

    private static synchronized Path script() throws IOException {
        if (script == null) {
            Path path = Files.createTempFile("vf-page-client-", ".py");
            try (InputStream input = VinylFuturePageClient.class.getResourceAsStream("/media/fetch_supplier_page.py")) {
                if (input == null) throw new IOException("Falta el cliente HTML");
                Files.copy(input, path, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                Files.deleteIfExists(path);
                throw ex;
            }
            path.toFile().deleteOnExit();
            script = path;
        }
        return script;
    }

    static Document fetch(String python, String url) throws IOException {
        URI uri = URI.create(url);
        if (!"https".equals(uri.getScheme()) || !List.of("www.deejay.de", "www.vinylfuture.com").contains(uri.getHost())
                || uri.getUserInfo() != null || uri.getPort() != -1) throw new IOException("URL del proveedor inválida");
        Path output = Files.createTempFile("vf-page-", ".html");
        Process process = null;
        try {
            VinylFutureRequestGate.awaitTurn();
            process = new ProcessBuilder(python, script().toString(), url, output.toString()).redirectErrorStream(true).start();
            if (!process.waitFor(40, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Tiempo agotado leyendo página del proveedor");
            }
            if (process.exitValue() != 0) throw new IOException(new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8));
            if (Files.size(output) > 5 * 1024 * 1024) throw new IOException("Página demasiado grande");
            return Jsoup.parse(output.toFile(), "UTF-8", url.replace("www.deejay.de", "www.vinylfuture.com"));
        } catch (InterruptedException ex) {
            if (process != null) process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Lectura de página interrumpida", ex);
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
