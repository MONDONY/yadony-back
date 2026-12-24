package com.yadony.api.matching;

import java.time.LocalDateTime;

/**
 * Première réponse du voyageur à une demande d'achat en ligne : une seule règle pour l'heure annoncée au client dans la
 * discussion et pour la relance ({@code ShoppingReplyReminderService}).
 */
public final class ShoppingReplyRules {

    private ShoppingReplyRules() {
    }

    /**
     * Le client attend encore la toute première réponse : discussion d'un achat en ligne ouverte, au premier tour. La
     * demande vient toujours du client et chacun répond à son tour, donc le premier tour suivant est du voyageur : il a
     * alors répondu, même si la balle est revenue chez lui.
     */
    public static boolean awaitingFirstReply(BidEntity bid) {
        return bid.getParcelKind() == ParcelKind.SHOPPING && bid.getStatus() == BidStatus.NEGOTIATING
                && bid.getNegotiationRound() <= 1;
    }

    /** Heure (UTC) à partir de laquelle un autre voyageur est proposé, nulle si le voyageur a déjà répondu. */
    static LocalDateTime replyDueAt(BidEntity bid, int firstReplyHours) {
        return awaitingFirstReply(bid) && bid.getCreatedAt() != null
                ? bid.getCreatedAt().plusHours(firstReplyHours) : null;
    }
}
