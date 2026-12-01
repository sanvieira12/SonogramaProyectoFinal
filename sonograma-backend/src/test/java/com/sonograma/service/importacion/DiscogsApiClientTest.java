package com.sonograma.service.importacion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DiscogsApiClientTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void resolvesMasterMainReleaseAndCachesRepeatedIds() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/masters/500", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, "{\"main_release\":600}");
        });
        server.createContext("/releases/600", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, """
                    {"title":"Album","year":2020,"artists":[{"name":"Artist"}],
                     "genres":["Electronic"],"labels":[{"name":"Label"}]}
                    """);
        });
        server.start();

        DiscogsApiClient client = client();
        var first = client.fetch("master", 500);
        var second = client.fetch("master", 500);

        assertThat(first.success()).isTrue();
        assertThat(first.masterId()).isEqualTo(500L);
        assertThat(first.resolvedReleaseId()).isEqualTo(600L);
        assertThat(second.cacheHit()).isTrue();
        assertThat(requests).hasValue(2);
    }

    @Test
    void prefersFirstDiscogsStyleForGenreAndFallsBackToFirstGenre() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/releases/703", exchange -> respond(exchange, 200, """
                {"title":"Styled","genres":["Electronic"],"styles":["Tech House","Minimal Techno"]}
                """));
        server.createContext("/releases/704", exchange -> respond(exchange, 200, """
                {"title":"Genre fallback","genres":["Electronic"],"styles":[]}
                """));
        server.createContext("/releases/705", exchange -> respond(exchange, 200, """
                {"title":"Null fallback","genres":["Electronic"],"styles":null}
                """));
        server.start();

        DiscogsApiClient client = client();

        assertThat(client.fetch("release", 703).genre()).isEqualTo("Tech House");
        assertThat(client.fetch("release", 704).genre()).isEqualTo("Electronic");
        assertThat(client.fetch("release", 705).genre()).isEqualTo("Electronic");
    }

    @Test
    void marketplaceMasterReferenceUsesTheExistingMasterResolutionPath() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/masters/875660", exchange ->
                respond(exchange, 200, "{\"main_release\":7240443}"));
        server.createContext("/releases/7240443", exchange ->
                respond(exchange, 200, "{\"title\":\"Marketplace release\",\"artists\":[{\"name\":\"Artist\"}]}"));
        server.start();

        var link = new DiscogsLinkParser().parse(
                "https://www.discogs.com/es/sell/list?master_id=875660"
        ).orElseThrow();
        var result = client().fetch(link.type(), link.id());

        assertThat(link.type()).isEqualTo("master");
        assertThat(link.id()).isEqualTo(875660L);
        assertThat(result.success()).isTrue();
        assertThat(result.masterId()).isEqualTo(875660L);
        assertThat(result.resolvedReleaseId()).isEqualTo(7240443L);
    }

    @Test
    void retriesRateLimitAndRespectsRetryAfter() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/releases/700", exchange -> {
            int call = requests.incrementAndGet();
            if (call == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                respond(exchange, 429, "{}");
            } else {
                respond(exchange, 200, """
                        {"title":"Recovered","artists":[{"name":"Artist"}]}
                        """);
            }
        });
        server.start();

        DiscogsApiClient client = client();
        long started = System.nanoTime();
        var recovered = client.fetch("release", 700);
        long elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(recovered.success()).isTrue();
        assertThat(requests).hasValue(2);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(900);
    }

    @Test
    void retriesTemporaryServerFailureAndHonorsRetryAfter() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/releases/701", exchange -> {
            if (requests.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                respond(exchange, 503, "{}");
            } else {
                respond(exchange, 200, "{\"title\":\"Recovered\",\"artists\":[{\"name\":\"Artist\"}]}");
            }
        });
        server.start();

        DiscogsApiClient client = client();
        long started = System.nanoTime();
        var recovered = client.fetch("release", 701);

        assertThat(recovered.success()).isTrue();
        assertThat(requests).hasValue(2);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .isGreaterThanOrEqualTo(900);
    }

    @Test
    void permanentHttpFailureDoesNotRetry() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/releases/702", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 404, "{}");
        });
        server.start();

        var result = client().fetch("release", 702);

        assertThat(result.success()).isFalse();
        assertThat(requests).hasValue(1);
    }

    @Test
    void recognizesTransientTimeoutAndConnectionFailures() {
        assertThat(DiscogsApiClient.isRetryableException(new HttpTimeoutException("timeout"))).isTrue();
        assertThat(DiscogsApiClient.isRetryableException(new ConnectException("reset"))).isTrue();
        assertThat(DiscogsApiClient.isRetryableException(new IllegalArgumentException("bad request"))).isFalse();
    }

    @Test
    void authenticationFailureStopsOnlyTheCurrentImportAndFreshSessionCanRecover() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/releases/", exchange -> {
            requests.incrementAndGet();
            if ("Discogs token=valid-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                respond(exchange, 200, "{\"title\":\"Recovered\",\"artists\":[{\"name\":\"Artist\"}]}");
            } else {
                respond(exchange, 401, "{}");
            }
        });
        server.start();
        var client = client();
        var session = client.newSession();
        assertThat(client.fetch(session, "release", 1).authenticationFailed()).isTrue();
        assertThat(client.fetch(session, "release", 2).authenticationFailed()).isTrue();
        assertThat(requests).hasValue(1);
        client.configureForTest("http://localhost:" + server.getAddress().getPort(), " valid-token ", 0L, 0);
        assertThat(client.fetch(client.newSession(), "release", 2).success()).isTrue();
        assertThat(requests).hasValue(2);
    }

    private DiscogsApiClient client() {
        DiscogsApiClient client = new DiscogsApiClient(
                new ObjectMapper(),
                HttpClient.newHttpClient(),
                2
        );
        client.configureForTest("http://localhost:" + server.getAddress().getPort(), "", 0L, 2);
        return client;
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
