package com.yadony.api.config;

import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpRequestFactory;
import com.google.api.client.http.HttpResponse;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Google répond en gzip (clés publiques des jetons, FCM). Avec httpclient5 5.6, le transport par défaut
 * de firebase-admin recevait un corps déjà décompressé mais toujours annoncé en gzip : « Not in GZIP
 * format », donc plus aucune connexion ni notification (staging, 22/12/2026). Le transport retenu doit
 * lire une réponse gzip, quelle que soit la version de httpclient5.
 */
@DisplayName("FirebaseConfig : transport HTTP et réponses gzip")
class FirebaseHttpTransportTest {

    private static final String BODY = "{\"kid\":\"certificat\"}";

    private HttpServer server;

    @BeforeEach
    void startServer() throws Exception {
        ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipped)) {
            gzip.write(BODY.getBytes(StandardCharsets.UTF_8));
        }
        byte[] payload = gzipped.toByteArray();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void readsGzipResponse() throws Exception {
        HttpRequestFactory requests = FirebaseConfig.httpTransport().createRequestFactory();
        GenericUrl url = new GenericUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/certs");

        HttpResponse response = requests.buildGetRequest(url).execute();

        assertThat(response.parseAsString()).isEqualTo(BODY);
    }
}
