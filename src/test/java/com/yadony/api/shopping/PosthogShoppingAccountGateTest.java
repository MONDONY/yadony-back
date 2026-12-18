package com.yadony.api.shopping;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Filtre des comptes du Shopping par le drapeau PostHog {@code shopping-achat-en-ligne} : éteint, aucun appel ; allumé,
 * seul un drapeau vrai ouvre l'accès. Tout le reste (clé absente, erreur, délai dépassé, réponse illisible, drapeau
 * absent ou faux) ferme l'accès, sans jamais lever. Réponses gardées 60 s, échecs 15 s ; ni la clé de projet ni
 * l'identifiant du compte n'apparaissent dans les journaux.
 */
@DisplayName("Filtre des comptes du Shopping par le drapeau PostHog")
class PosthogShoppingAccountGateTest {

    private static final String KEY = "phc_cle_projet_de_test";
    private static final String HOST = "https://ph.test";
    private static final String UID = "uid-firebase-testeur";
    private static final String FLAGS_URL = HOST + "/flags?v=2";

    private final AtomicLong nanos = new AtomicLong();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private ListAppender<ILoggingEvent> logs;

    @AfterEach
    void detachLogs() {
        if (logs != null) {
            ((Logger) LoggerFactory.getLogger(PosthogShoppingAccountGate.class)).detachAppender(logs);
        }
    }

    private static ShoppingProperties properties(boolean gateEnabled, String key, String host) {
        return new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true, gateEnabled, key, host);
    }

    private PosthogShoppingAccountGate gate(boolean gateEnabled, String key) {
        return new PosthogShoppingAccountGate(properties(gateEnabled, key, HOST), builder.build(), nanos::get);
    }

    private PosthogShoppingAccountGate gate() {
        return gate(true, KEY);
    }

    private void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    private void expectFlags(String json) {
        server.expect(once(), requestTo(FLAGS_URL))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }

    private static String v2(boolean enabled) {
        return """
                {"flags":{"shopping-achat-en-ligne":{"key":"shopping-achat-en-ligne","enabled":%s,
                "reason":{"code":"condition_match"},"metadata":{"id":1,"version":3}}},
                "errorsWhileComputingFlags":false,"requestId":"r-1"}
                """.formatted(enabled);
    }

    private ListAppender<ILoggingEvent> captureLogs() {
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(PosthogShoppingAccountGate.class)).addAppender(logs);
        return logs;
    }

    // ── Filtre éteint ────────────────────────────────────────────────────────

    @Test
    @DisplayName("filtre éteint : tout compte passe, aucun appel à PostHog (même sans clé)")
    void gateOff_allowsEveryoneWithoutCallingPosthog() {
        PosthogShoppingAccountGate gate = gate(false, "");

        assertThat(gate.allows(UID)).isTrue();
        assertThat(gate.allows("uid-autre")).isTrue();

        server.verify(); // aucune requête attendue : toute requête aurait échoué
    }

    // ── Réponses de PostHog ──────────────────────────────────────────────────

    @Test
    @DisplayName("drapeau vrai : accès ; requête POST /flags?v=2 avec la clé de projet et l'UID Firebase seulement")
    void flagTrue_allows_andSendsOnlyKeyAndUid() {
        server.expect(once(), requestTo(FLAGS_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"api_key\":\"" + KEY + "\",\"distinct_id\":\"" + UID + "\"}", true))
                .andExpect(jsonPath("$.length()").value(2))
                .andRespond(withSuccess(v2(true), MediaType.APPLICATION_JSON));

        assertThat(gate().allows(UID)).isTrue();
        server.verify();
    }

    @Test
    @DisplayName("drapeau faux : refus")
    void flagFalse_refuses() {
        expectFlags(v2(false));

        assertThat(gate().allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("ancien format featureFlags : vrai ouvre, faux ferme")
    void legacyFormat_isUnderstood() {
        expectFlags("{\"featureFlags\":{\"shopping-achat-en-ligne\":true}}");
        assertThat(gate().allows(UID)).isTrue();
        server.verify();

        server.reset();
        expectFlags("{\"featureFlags\":{\"shopping-achat-en-ligne\":false}}");
        assertThat(gate().allows("uid-autre")).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("drapeau absent de la réponse (autres drapeaux seulement) : refus")
    void flagAbsent_refuses() {
        expectFlags("""
                {"flags":{"nouvel-accueil":{"key":"nouvel-accueil","enabled":true}},"errorsWhileComputingFlags":false}
                """);

        assertThat(gate().allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("enabled qui n'est pas un booléen vrai : refus")
    void enabledNotABoolean_refuses() {
        expectFlags("{\"flags\":{\"shopping-achat-en-ligne\":{\"enabled\":\"true\"}}}");

        assertThat(gate().allows(UID)).isFalse();
        server.verify();
    }

    // ── Échecs : toujours un refus, jamais une exception ─────────────────────

    @Test
    @DisplayName("PostHog répond 500 : refus, aucune exception")
    void serverError_refuses() {
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withServerError());

        assertThat(gate().allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("délai dépassé : refus, aucune exception")
    void timeout_refuses() {
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withException(new SocketTimeoutException("Read timed out")));

        assertThat(gate().allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("JSON illisible, corps vide ou tableau : refus, aucune exception")
    void unreadableResponse_refuses() {
        expectFlags("{pas du json");
        assertThat(gate().allows(UID)).isFalse();
        server.verify();

        server.reset();
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withSuccess());
        assertThat(gate().allows("uid-2")).isFalse();
        server.verify();

        server.reset();
        expectFlags("[true]");
        assertThat(gate().allows("uid-3")).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("clé de projet absente : refus sans appel")
    void missingKey_refusesWithoutCalling() {
        assertThat(gate(true, "").allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("compte sans UID : refus sans appel")
    void blankUid_refusesWithoutCalling() {
        PosthogShoppingAccountGate gate = gate();

        assertThat(gate.allows(null)).isFalse();
        assertThat(gate.allows("  ")).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("quota PostHog dépassé ou erreur de calcul sans le drapeau : refus")
    void quotaLimitedOrComputationErrors_refuse() {
        expectFlags("{\"flags\":{},\"quotaLimited\":[\"feature_flags\"]}");
        assertThat(gate().allows(UID)).isFalse();
        server.verify();

        server.reset();
        expectFlags("{\"flags\":{},\"errorsWhileComputingFlags\":true}");
        assertThat(gate().allows("uid-2")).isFalse();
        server.verify();
    }

    // ── Cache ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("réponse gardée 60 s : le deuxième appel ne part pas, un appel après 60 s repart")
    void decisionsAreCachedSixtySeconds() {
        PosthogShoppingAccountGate gate = gate();
        expectFlags(v2(true));

        assertThat(gate.allows(UID)).isTrue();
        advance(Duration.ofSeconds(59));
        assertThat(gate.allows(UID)).isTrue();
        server.verify();

        server.reset();
        expectFlags(v2(false));
        advance(Duration.ofSeconds(2));
        assertThat(gate.allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("refus gardé 60 s aussi : une rafale d'un compte hors drapeau ne martèle pas PostHog")
    void refusalsAreCachedToo() {
        PosthogShoppingAccountGate gate = gate();
        expectFlags(v2(false));

        for (int i = 0; i < 20; i++) {
            assertThat(gate.allows(UID)).isFalse();
        }
        advance(Duration.ofSeconds(59));
        assertThat(gate.allows(UID)).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("échec gardé 15 s seulement : PostHog revenu, l'accès revient vite")
    void failuresAreCachedFifteenSeconds() {
        PosthogShoppingAccountGate gate = gate();
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withServerError());

        assertThat(gate.allows(UID)).isFalse();
        advance(Duration.ofSeconds(14));
        assertThat(gate.allows(UID)).isFalse();
        server.verify();

        server.reset();
        expectFlags(v2(true));
        advance(Duration.ofSeconds(2));
        assertThat(gate.allows(UID)).isTrue();
        server.verify();
    }

    @Test
    @DisplayName("chaque compte a sa propre réponse")
    void eachAccountIsAskedSeparately() {
        PosthogShoppingAccountGate gate = gate();
        server.expect(once(), requestTo(FLAGS_URL)).andExpect(jsonPath("$.distinct_id").value(UID))
                .andRespond(withSuccess(v2(true), MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(FLAGS_URL)).andExpect(jsonPath("$.distinct_id").value("uid-autre"))
                .andRespond(withSuccess(v2(false), MediaType.APPLICATION_JSON));

        assertThat(gate.allows(UID)).isTrue();
        assertThat(gate.allows("uid-autre")).isFalse();
        assertThat(gate.allows(UID)).isTrue();
        server.verify();
    }

    // ── Journaux ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("journaux : le motif seulement, jamais la clé de projet ni l'UID du compte")
    void logsNeverCarryTheKeyNorTheUid() {
        ListAppender<ILoggingEvent> captured = captureLogs();
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withServerError());
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withException(new SocketTimeoutException(KEY + " " + UID)));
        server.expect(once(), requestTo(FLAGS_URL)).andRespond(withSuccess("{" + KEY, MediaType.APPLICATION_JSON));
        PosthogShoppingAccountGate gate = gate();

        gate.allows("uid-a-" + UID);
        gate.allows("uid-b-" + UID);
        gate.allows("uid-c-" + UID);
        gate(true, "").allows(UID);
        server.verify();

        assertThat(captured.list).hasSizeGreaterThanOrEqualTo(4);
        for (ILoggingEvent event : captured.list) {
            assertThat(event.getFormattedMessage()).doesNotContain(KEY).doesNotContain(UID);
            assertThat(event.getThrowableProxy()).as("aucune pile : le message d'une exception peut tout citer").isNull();
        }
    }

    // ── Client de production ─────────────────────────────────────────────────

    @Test
    @DisplayName("client de production : jamais HttpURLConnection (un POST redirigé perdrait son corps)")
    void productionClientDoesNotUseHttpUrlConnection() {
        PosthogShoppingAccountGate gate = new PosthogShoppingAccountGate(properties(true, KEY, HOST));

        RestClient restClient = (RestClient) ReflectionTestUtils.getField(gate, "restClient");
        ClientHttpRequestFactory factory =
                (ClientHttpRequestFactory) ReflectionTestUtils.getField(restClient, "clientRequestFactory");
        assertThat(factory).isNotInstanceOf(SimpleClientHttpRequestFactory.class);
    }

    @Test
    @DisplayName("client de production : PostHog qui ne répond pas est abandonné en 1,5 s, refus")
    void productionClientGivesUpAfterTheTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/flags", exchange -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        slow.start();
        try {
            PosthogShoppingAccountGate gate = new PosthogShoppingAccountGate(properties(true, KEY,
                    "http://127.0.0.1:" + slow.getAddress().getPort()));

            long start = System.nanoTime();
            boolean allowed = gate.allows(UID);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertThat(allowed).isFalse();
            assertThat(elapsedMs).isBetween(1_000L, 4_000L);
        } finally {
            release.countDown();
            slow.stop(0);
        }
    }
}
