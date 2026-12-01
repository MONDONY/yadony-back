package com.yadony.api.requests.service;

import com.yadony.api.common.customs.CustomsValuePolicy;
import com.yadony.api.requests.entity.PackageRequestEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Valeur estimée du colis posée sur une demande d'envoi (création, brouillon, édition) et relue à sa publication.
 *
 * <p>La décision (seuil de 500 €, signature exigée) appartient à {@link CustomsValuePolicy} ; ici on n'écrit que
 * son résultat, et on reconstruit le verdict enregistré pour la publication d'un brouillon.
 */
final class PackageRequestParcelValue {

    private PackageRequestParcelValue() {
    }

    /**
     * Pose le montant saisi, sa devise, l'équivalent euros et, au-delà de 500 € avec la case cochée seulement,
     * l'heure de la signature douane. Sinon l'heure est remise à null : à 500 € et moins la case est ignorée, et
     * un brouillon au-delà de 500 € sans case n'a rien signé. Sans valeur ({@code assessment} nul), les quatre
     * champs sont remis à null.
     */
    static void apply(PackageRequestEntity request, CustomsValuePolicy.Assessment assessment, Boolean acknowledged,
                      LocalDateTime signedAt) {
        if (assessment == null) {
            request.setParcelValueAmount(null);
            request.setParcelValueCurrency(null);
            request.setParcelValueEur(null);
            request.setCustomsRiskAcknowledgedAt(null);
            return;
        }
        request.setParcelValueAmount(assessment.amount());
        request.setParcelValueCurrency(assessment.currency());
        request.setParcelValueEur(assessment.eur());
        request.setCustomsRiskAcknowledgedAt(
                assessment.highValue() && Boolean.TRUE.equals(acknowledged) ? signedAt : null);
    }

    /**
     * Verdict enregistré sur la demande, relu sans reconversion au taux du jour : la décision prise à la saisie
     * reste la même si le taux bouge avant la publication. {@code null} pour une demande sans valeur (ancienne
     * app), qui n'a rien à signer.
     */
    static CustomsValuePolicy.Assessment stored(PackageRequestEntity request) {
        if (request.getParcelValueAmount() == null) {
            return null;
        }
        return new CustomsValuePolicy.Assessment(request.getParcelValueAmount(), request.getParcelValueCurrency(),
                request.getParcelValueEur(), isHighValue(request.getParcelValueEur()));
    }

    /** Pastille « Colis > 500 € » : équivalent euros enregistré strictement au-dessus du seuil ; false sans valeur. */
    static boolean isHighValue(BigDecimal parcelValueEur) {
        return parcelValueEur != null && parcelValueEur.compareTo(CustomsValuePolicy.THRESHOLD_EUR) > 0;
    }
}
