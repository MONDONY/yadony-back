package com.yadony.api.matching;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Réglages du fil de négociation porté par un bid.
 *
 * <p>Clés propres à {@code matching/} plutôt que réutilisation de
 * {@code yadony.requests.*} : les deux flux de négociation doivent pouvoir
 * diverger sans qu'un package en pilote un autre. Les valeurs par défaut sont
 * alignées sur celles de la négociation de demande d'envoi.
 *
 * <p>Fil d'une commande en ligne (shopping, lot 3) : tours illimités, mais fermé après
 * {@code shoppingInactivityHours} sans message (7 jours), et au plus
 * {@code shoppingMaxMessagesPerHour} messages par auteur et par heure. Passé {@code shoppingFirstReplyHours} sans
 * première réponse du voyageur, le client est invité à en choisir un autre (lot 4).
 */
@ConfigurationProperties(prefix = "yadony.matching.negotiation")
public record MatchingNegotiationConfig(
        int maxRounds,
        int inactivityHours,
        int awaitingPaymentHours,
        String expireCheckCron,
        @DefaultValue("168") int shoppingInactivityHours,
        @DefaultValue("20") int shoppingMaxMessagesPerHour,
        @DefaultValue("24") int shoppingFirstReplyHours
) {

    @ConstructorBinding
    public MatchingNegotiationConfig {
    }

    /** Arité d'avant la relance de première réponse (lot 4) : 24 h. */
    public MatchingNegotiationConfig(int maxRounds, int inactivityHours, int awaitingPaymentHours,
                                     String expireCheckCron, int shoppingInactivityHours,
                                     int shoppingMaxMessagesPerHour) {
        this(maxRounds, inactivityHours, awaitingPaymentHours, expireCheckCron, shoppingInactivityHours,
                shoppingMaxMessagesPerHour, 24);
    }

    /** Arité d'avant le fil shopping (lot 3) : 168 h et 20 messages par heure. */
    public MatchingNegotiationConfig(int maxRounds, int inactivityHours, int awaitingPaymentHours,
                                     String expireCheckCron) {
        this(maxRounds, inactivityHours, awaitingPaymentHours, expireCheckCron, 168, 20);
    }
}
