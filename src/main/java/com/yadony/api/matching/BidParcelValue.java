package com.yadony.api.matching;

import com.yadony.api.common.customs.CustomsValuePolicy;

import java.time.LocalDateTime;

/**
 * Valeur estimée du colis posée sur un bid, la même pour les trois créations (offre ferme
 * {@code BidService.createBid}, paiement carte {@code BidCheckoutService.checkout}, colis repris
 * compris, proposition de prix {@code BidNegotiationService.propose}).
 *
 * <p>La décision (seuil de 500 €, signature exigée) appartient à {@link CustomsValuePolicy} ; ici on
 * n'écrit que son résultat, après {@code requireAcknowledgement}.
 */
final class BidParcelValue {

    private BidParcelValue() {
    }

    /**
     * Pose le montant saisi, sa devise (celle du trajet), l'équivalent euros et l'heure de la signature
     * douane. L'app affiche l'avertissement de saisie quelle que soit la valeur : une case cochée est
     * enregistrée à toute valeur (preuve). Au-delà de 500 €, {@code requireAcknowledgement} l'a déjà
     * exigée ; en dessous, une ancienne app qui ne l'envoie pas n'a rien signé (heure nulle).
     * Sans valeur (ancienne app, {@code assessment} nul), les quatre champs sont remis à null.
     */
    static void apply(BidEntity bid, CustomsValuePolicy.Assessment assessment, Boolean acknowledged,
                      LocalDateTime signedAt) {
        if (assessment == null) {
            bid.setParcelValueAmount(null);
            bid.setParcelValueCurrency(null);
            bid.setParcelValueEur(null);
            bid.setCustomsRiskAcknowledgedAt(null);
            return;
        }
        bid.setParcelValueAmount(assessment.amount());
        bid.setParcelValueCurrency(assessment.currency());
        bid.setParcelValueEur(assessment.eur());
        bid.setCustomsRiskAcknowledgedAt(
                assessment.highValue() || Boolean.TRUE.equals(acknowledged) ? signedAt : null);
    }
}
