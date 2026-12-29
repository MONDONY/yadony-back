package com.yadony.api.notifications;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Délais de calme entre deux push d'un même flux (plan de réduction du bruit, étape 3).
 * Après un push, les suivants du même flux restent dans le feed (le chat garde ses messages)
 * sans faire sonner, le temps du délai. Le premier push a déjà amené la personne à ouvrir
 * l'app, où elle retrouve tout ; au-delà du délai, le push suivant remplace l'ancien grâce à
 * {@link PushCollapseKey}.
 *
 * <p>Messages d'une conversation : si l'un d'eux a été retenu, la conversation est rendue par
 * {@link #takeDueConversations()} à la fin du délai, pour une relance unique. Sans elle, une
 * personne qui n'a pas entendu la première sonnerie n'apprenait jamais l'existence des suivants.
 *
 * <p>Mémoire du processus (Caffeine) : un redémarrage remet les délais à zéro, ce qui coûte au
 * pire un push de plus ou une relance perdue. Un type critique n'est jamais retenu : il porte un repli SMS.
 */
@Component
public class PushThrottle {

    enum Rule {
        /** Conversation, ticket support, fil de négociation : une sonnerie, puis le calme. */
        CHAT(Duration.ofMinutes(5)),
        /** Demandes sur un même trajet : le voyageur ouvre l'app et les voit toutes. */
        NEW_BIDS(Duration.ofMinutes(15)),
        /** Même événement pour plusieurs colis d'une personne (arrivée, annulation...). */
        BURST(Duration.ofMinutes(2)),
        /**
         * Même trajet ou même demande signalé par plusieurs sources (deux alertes qui le
         * couvrent, une alerte et un abonnement au voyageur, un colis compatible) : une seule
         * sonnerie, les autres restent dans le feed.
         */
        SAME_SUBJECT(Duration.ofHours(24)),
        /** Colis d'une ville voisine : une sonnerie par personne et par jour, toutes demandes confondues. */
        NEARBY(Duration.ofHours(24));

        final Duration window;

        Rule(Duration window) {
            this.window = window;
        }
    }

    /** Types émis en série pour une même personne par un seul événement. */
    static final Set<String> BURST_TYPES = Set.of("TRIP_ARRIVED", "TRIP_CANCELLED", "BID_EXPIRED", "BID_REJECTED");

    /** Découverte d'un trajet ou d'une demande : alertes, abonnements, colis compatibles. */
    static final Set<String> DISCOVERY_TYPES = Set.of("CORRIDOR_ALERT", "TRAVELER_NEW_ANNOUNCEMENT", "PACKAGE_MATCH",
            "SEARCH_SUGGESTION");

    /**
     * Donnée d'un {@code PACKAGE_MATCH} élargi : le trajet du voyageur n'a qu'une ville en commun avec la
     * demande, l'autre est dans le même pays.
     */
    public static final String MATCH_KEY = "match";
    public static final String MATCH_NEARBY = "NEARBY";

    /** Conversation dont au moins un message a été retenu pour {@code recipientId}. */
    public record HeldConversation(UUID recipientId, UUID conversationId) {}

    private final Map<Rule, Cache<String, Boolean>> recent = new EnumMap<>(Rule.class);

    /** Conversations en attente de relance, sous la même clé que leur délai dans {@link #recent}. */
    private final Cache<String, HeldConversation> heldConversations;

    @Autowired
    public PushThrottle() {
        this(Ticker.systemTicker());
    }

    PushThrottle(Ticker ticker) {
        for (Rule rule : Rule.values()) {
            recent.put(rule, Caffeine.newBuilder()
                    .ticker(ticker)
                    .maximumSize(200_000)
                    .expireAfterWrite(rule.window)
                    .build());
        }
        heldConversations = Caffeine.newBuilder()
                .ticker(ticker)
                .maximumSize(200_000)
                .expireAfterWrite(Duration.ofHours(1))
                .build();
    }

    /**
     * Le push doit-il être retenu ? Le premier de son flux passe et ouvre le délai ; les suivants
     * sont retenus jusqu'à son expiration. Atomique : deux envois simultanés n'en laissent
     * passer qu'un.
     */
    public boolean hold(UUID userId, String type, Map<String, String> data) {
        if (userId == null || type == null || NotificationTypes.isCritical(type)) {
            return false;
        }
        // La sonnerie du jour se prend AVANT d'ouvrir le délai de la demande : prise après, une demande qui
        // la trouve épuisée aurait déjà fait taire une alerte de route sur cette même demande.
        boolean nearby = isNearbyMatch(type, data);
        if (nearby && recent.get(Rule.NEARBY).asMap().putIfAbsent(userId.toString(), Boolean.TRUE) != null) {
            return true;
        }
        return streamFor(type, data == null ? Map.of() : data)
                .map(stream -> {
                    String key = userId + "|" + stream.key();
                    boolean held = recent.get(stream.rule()).asMap().putIfAbsent(key, Boolean.TRUE) != null;
                    if (nearby && held) {
                        release(userId, type, data); // la demande a déjà sonné : la sonnerie du jour reste due
                    }
                    if ("NEW_MESSAGE".equals(type)) {
                        trackConversation(key, userId, data, held);
                    }
                    return held;
                })
                .orElse(false);
    }

    /**
     * Le push laissé passer par {@link #hold} n'est finalement pas parti (heures calmes, plafond du jour) :
     * rend la sonnerie du jour des colis d'une ville voisine. Les autres délais ne changent pas.
     */
    public void release(UUID userId, String type, Map<String, String> data) {
        if (userId != null && isNearbyMatch(type, data)) {
            recent.get(Rule.NEARBY).invalidate(userId.toString());
        }
    }

    private static boolean isNearbyMatch(String type, Map<String, String> data) {
        return "PACKAGE_MATCH".equals(type) && data != null && MATCH_NEARBY.equals(data.get(MATCH_KEY));
    }

    /** Message retenu : relance à prévoir. Message qui sonne : il annonce aussi les précédents. */
    private void trackConversation(String key, UUID userId, Map<String, String> data, boolean held) {
        if (!held) {
            heldConversations.invalidate(key);
            return;
        }
        NotificationGroupKey.uuid(data, "conversationId").ifPresent(id ->
                heldConversations.put(key, new HeldConversation(userId, UUID.fromString(id))));
    }

    /**
     * Retire et rend les conversations dont un message a été retenu et dont le délai de calme est
     * terminé. Chacune n'est rendue qu'une fois ; l'appelant décide s'il y a encore lieu de relancer.
     */
    public List<HeldConversation> takeDueConversations() {
        Cache<String, Boolean> chat = recent.get(Rule.CHAT);
        List<HeldConversation> due = new ArrayList<>();
        for (String key : heldConversations.asMap().keySet()) {
            if (chat.getIfPresent(key) == null) {
                HeldConversation held = heldConversations.asMap().remove(key);
                if (held != null) {
                    due.add(held);
                }
            }
        }
        return due;
    }

    record Stream(Rule rule, String key) {}

    static Optional<Stream> streamFor(String type, Map<String, String> data) {
        return switch (type) {
            // SUPPORT_MESSAGE n'est volontairement pas ici : une réponse du support n'est pas du bruit,
            // et deux réponses à quelques secondes d'écart doivent toutes deux atteindre l'utilisateur.
            case "NEW_MESSAGE", "bid_negotiation_message", "negotiation_counter" ->
                    PushCollapseKey.of(type, data).map(key -> new Stream(Rule.CHAT, key));
            case "BID_CREATED" ->
                    NotificationGroupKey.of(type, data).map(key -> new Stream(Rule.NEW_BIDS, key));
            default -> {
                if (BURST_TYPES.contains(type)) {
                    yield Optional.of(new Stream(Rule.BURST, type));
                }
                if (DISCOVERY_TYPES.contains(type)) {
                    // Le récapitulatif de 9 h n'a pas d'identifiant : il n'est jamais retenu.
                    yield NotificationGroupKey.uuid(data, "announcementId").map(id -> "trip:" + id)
                            .or(() -> NotificationGroupKey.uuid(data, "requestId").map(id -> "request:" + id))
                            .map(key -> new Stream(Rule.SAME_SUBJECT, key));
                }
                yield Optional.empty();
            }
        };
    }
}
