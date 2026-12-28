package com.yadony.api.notifications;

import java.util.UUID;

/**
 * Lecture, côté {@code notifications/}, des litiges encore ouverts d'un colis. Implémentée par {@code disputes/} :
 * les notifications ne dépendent jamais de ses services.
 *
 * <p>Un colis peut porter deux litiges à la fois (remise jamais confirmée, puis absence restée sans réponse). Pour
 * les parties c'est un seul problème : « Litige ouvert » part au premier, « Litige résolu » au dernier.
 */
public interface OpenDisputeLookup {

    /** Un litige d'un autre type est-il déjà ouvert sur ce colis, avant celui de type {@code disputeType} ? */
    boolean hasEarlierOpenDispute(UUID bidId, String disputeType);

    /** Reste-t-il un litige ouvert sur ce colis, en dehors de {@code disputeId} ? */
    boolean hasOtherOpenDispute(UUID bidId, UUID disputeId);
}
