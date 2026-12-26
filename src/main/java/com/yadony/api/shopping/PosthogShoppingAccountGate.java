package com.yadony.api.shopping;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCallInterceptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.http.MediaType;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.Map;

/**
 * Comptes autorisés au shopping d'après le drapeau booléen PostHog {@value #FLAG_KEY} (conditions sur le
 * {@code distinct_id}, l'UID Firebase du compte) : la liste des testeurs vit dans PostHog seulement, celle qui décide
 * déjà de ce que l'app montre.
 *
 * <p>Filtre éteint ({@code yadony.shopping.posthog-gate-enabled}) : tout compte, aucun appel. Allumé : POST
 * {@code {host}/flags?v=2} avec la clé de projet et l'UID, rien d'autre (ni nom, ni e-mail, ni téléphone) ; le compte
 * passe si {@code flags.<drapeau>.enabled} vaut {@code true} (ou, ancien format, {@code featureFlags.<drapeau>}).
 * Fermé dans tous les autres cas, sans jamais lever : clé absente, PostHog injoignable, délai de 1,5 s dépassé
 * (connexion ou lecture), statut d'erreur, réponse illisible, drapeau absent ou faux.
 *
 * <p>Réponse gardée {@link #DECISION_TTL} par compte, refus compris (une rafale d'un même compte ne martèle pas
 * PostHog, un compte ajouté ou retiré dans PostHog est pris en compte en une minute au plus) ; un échec n'est gardé que
 * {@link #FAILURE_TTL}, pour rouvrir vite quand PostHog revient. Cache Caffeine borné à {@link #MAX_ENTRIES} comptes.
 *
 * <p>Journaux : le motif d'un échec seulement (statut HTTP ou type d'erreur), jamais la clé, l'UID ni le message d'une
 * exception (qui peut citer l'URL ou la réponse).
 */
@Component
class PosthogShoppingAccountGate implements ShoppingAccountGate {

    private static final Logger log = LoggerFactory.getLogger(PosthogShoppingAccountGate.class);

    /** Drapeau PostHog (booléen) des comptes autorisés, le même que lit l'app. */
    static final String FLAG_KEY = "shopping-achat-en-ligne";
    static final Duration TIMEOUT = Duration.ofMillis(1_500);
    static final Duration DECISION_TTL = Duration.ofSeconds(60);
    static final Duration FAILURE_TTL = Duration.ofSeconds(15);
    static final long MAX_ENTRIES = 10_000;

    /** Réponse de PostHog pour un compte ; {@code FAILED} : pas de réponse exploitable, gardée moins longtemps. */
    enum Decision {
        ALLOWED, DENIED, FAILED;

        Duration ttl() {
            return this == FAILED ? FAILURE_TTL : DECISION_TTL;
        }
    }

    private final ShoppingProperties properties;
    private final RestClient restClient;
    private final Cache<String, Decision> decisions;

    @Autowired
    PosthogShoppingAccountGate(ShoppingProperties properties) {
        this(properties, withTimeouts(), Ticker.systemTicker());
    }

    PosthogShoppingAccountGate(ShoppingProperties properties, RestClient restClient, Ticker ticker) {
        this.properties = properties;
        this.restClient = restClient;
        this.decisions = Caffeine.newBuilder()
                .maximumSize(MAX_ENTRIES)
                .expireAfter(new Expiry<String, Decision>() {
                    @Override
                    public long expireAfterCreate(String uid, Decision decision, long currentTime) {
                        return decision.ttl().toNanos();
                    }

                    @Override
                    public long expireAfterUpdate(String uid, Decision decision, long currentTime,
                                                  long currentDuration) {
                        return decision.ttl().toNanos();
                    }

                    @Override
                    public long expireAfterRead(String uid, Decision decision, long currentTime,
                                                long currentDuration) {
                        return currentDuration;
                    }
                })
                .ticker(ticker)
                .build();
    }

    /**
     * Délais durs de 1,5 s (connexion et lecture) : la création d'un colis attend cette réponse. Jamais
     * {@code SimpleClientHttpRequestFactory} ({@code HttpURLConnection} repost une redirection SANS le corps, voir
     * {@code DiditClient}) ; corps sérialisé d'abord ({@link BufferingClientHttpRequestFactory}) : longueur connue,
     * pas d'envoi en flux.
     */
    private static RestClient withTimeouts() {
        return RestClient.builder()
                .requestFactory(new BufferingClientHttpRequestFactory(
                        ClientHttpRequestFactoryBuilder.detect()
                                .build(ClientHttpRequestFactorySettings.defaults()
                                        .withConnectTimeout(TIMEOUT)
                                        .withReadTimeout(TIMEOUT))))
                .requestInterceptor(new ServiceCallInterceptor(ObservedService.OTHER))
                .build();
    }

    @Override
    public boolean allows(String firebaseUid) {
        if (!properties.posthogGateEnabled()) {
            return true;
        }
        if (firebaseUid == null || firebaseUid.isBlank()) {
            return false;
        }
        try {
            return decisions.get(firebaseUid, this::ask) == Decision.ALLOWED;
        } catch (RuntimeException e) {
            // ask ne lève pas ; filet si le cache lui-même échoue : fermé, jamais un 500.
            log.warn("Shopping : filtre des comptes en échec ({}), accès refusé", e.getClass().getSimpleName());
            return false;
        }
    }

    private Decision ask(String firebaseUid) {
        String key = properties.posthogProjectKey();
        if (key.isEmpty()) {
            log.warn("Shopping : filtre PostHog allumé sans clé de projet (YADONY_POSTHOG_PROJECT_KEY), accès refusé");
            return Decision.FAILED;
        }
        try {
            JsonNode body = restClient.post()
                    .uri(properties.posthogHost() + "/flags?v=2")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(Map.of("api_key", key, "distinct_id", firebaseUid))
                    .retrieve()
                    .body(JsonNode.class);
            Decision decision = decide(body);
            if (decision == Decision.FAILED) {
                log.warn("Shopping : réponse PostHog inexploitable pour le drapeau {}, accès refusé", FLAG_KEY);
            }
            return decision;
        } catch (RuntimeException e) {
            log.warn("Shopping : drapeau PostHog injoignable ({}), accès refusé", reason(e));
            return Decision.FAILED;
        }
    }

    /**
     * Lecture de la réponse de {@code /flags} : format v2 ({@code flags.<drapeau>.enabled}), puis ancien format
     * ({@code featureFlags.<drapeau>}, booléen ou variante). Drapeau absent : refus ordinaire, sauf si PostHog dit ne
     * pas avoir pu le calculer ({@code errorsWhileComputingFlags}, quota dépassé) : échec, gardé moins longtemps.
     */
    static Decision decide(JsonNode body) {
        if (body == null || !body.isObject()) {
            return Decision.FAILED;
        }
        JsonNode flag = body.path("flags").path(FLAG_KEY);
        if (flag.isObject()) {
            JsonNode enabled = flag.path("enabled");
            return enabled.isBoolean() && enabled.booleanValue() ? Decision.ALLOWED : Decision.DENIED;
        }
        JsonNode legacy = body.path("featureFlags").path(FLAG_KEY);
        if (legacy.isBoolean()) {
            return legacy.booleanValue() ? Decision.ALLOWED : Decision.DENIED;
        }
        if (legacy.isTextual() && !legacy.asText().isBlank()) {
            return Decision.ALLOWED;
        }
        if (body.path("errorsWhileComputingFlags").asBoolean(false) || quotaLimited(body)) {
            return Decision.FAILED;
        }
        return Decision.DENIED;
    }

    private static boolean quotaLimited(JsonNode body) {
        for (JsonNode limited : body.path("quotaLimited")) {
            if ("feature_flags".equals(limited.asText())) {
                return true;
            }
        }
        return false;
    }

    /** Motif d'un échec sans son message : statut HTTP, sinon le type de l'erreur et de sa cause. */
    private static String reason(RuntimeException e) {
        if (e instanceof RestClientResponseException response) {
            return "HTTP " + response.getStatusCode().value();
        }
        Throwable cause = e.getCause();
        return cause == null ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + " / " + cause.getClass().getSimpleName();
    }
}
