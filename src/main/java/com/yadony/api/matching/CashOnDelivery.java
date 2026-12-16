package com.yadony.api.matching;

import com.yadony.api.payments.cash.PaymentMethod;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * Transport d'une commande en ligne payé en espèces à la livraison (shopping lot 4) : le destinataire remet l'argent au
 * voyageur, qui garde le colis tant qu'il n'est pas payé. Règle unique du « montant à encaisser », lue par les push du fil
 * de négociation, la réception côté destinataire et la page de suivi publique.
 *
 * <p>Un colis ordinaire en espèces n'est jamais concerné : il se règle à la remise, au départ, et ses textes ne changent
 * pas.
 */
public final class CashOnDelivery {

    /** Statuts où le colis est accepté et pas encore livré : il reste de l'argent à remettre au voyageur. */
    private static final Set<BidStatus> DUE_STATUSES = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    private CashOnDelivery() {}

    /** Montant à remettre au voyageur, dans la devise du trajet, jamais converti. */
    public record Due(BigDecimal amount, String currency) {}

    /** Commande en ligne ({@link ParcelKind#SHOPPING}) dont le transport se paie en espèces. */
    public static boolean applies(BidEntity bid) {
        return bid != null && bid.getParcelKind() == ParcelKind.SHOPPING
                && bid.getPaymentMethod() == PaymentMethod.CASH;
    }

    /**
     * Ce que le destinataire remet au voyageur : le prix accordé, frais de service compris ({@code negotiatedGrossEur},
     * dans la devise du trajet malgré son nom), tant que le colis est accepté et pas encore livré. Vide pour un colis
     * ordinaire, un paiement en ligne, un accord pas encore confirmé ({@code PENDING}) ou un colis livré.
     */
    public static Optional<Due> due(BidEntity bid) {
        if (!applies(bid) || bid.getNegotiatedGrossEur() == null || !DUE_STATUSES.contains(bid.getStatus())) {
            return Optional.empty();
        }
        return Optional.of(new Due(bid.getNegotiatedGrossEur(), bid.getCurrency()));
    }
}
