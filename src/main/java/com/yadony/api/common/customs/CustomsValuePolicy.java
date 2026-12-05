package com.yadony.api.common.customs;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.payments.currency.ExchangeRateService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * Règle unique de la valeur estimée d'un colis : au-delà de 500 € (seuil strict, converti
 * au taux exact, sans arrondi préalable), l'expéditeur doit signer l'avertissement sur le
 * risque de saisie douanière. Partagée par la création d'une proposition et d'une demande de colis.
 */
@Component
public class CustomsValuePolicy {

    /** Seuil en euros : une valeur strictement supérieure déclenche la signature douane. */
    public static final BigDecimal THRESHOLD_EUR = new BigDecimal("500");

    /** Valeur déclarée, son équivalent en euros (4 décimales) et le verdict du seuil. */
    public record Assessment(BigDecimal amount, String currency, BigDecimal eur, boolean highValue) {
    }

    private final ExchangeRateService rates;

    public CustomsValuePolicy(ExchangeRateService rates) {
        this.rates = rates;
    }

    /**
     * Évalue la valeur déclarée. Retourne {@code null} si aucun montant n'est fourni
     * (ancienne version de l'app). L'absence de taux de change (exchange-rate-missing)
     * remonte telle quelle : on ne devine jamais un verdict sans taux.
     */
    public Assessment assess(BigDecimal amount, String currency) {
        if (amount == null) {
            return null;
        }
        BigDecimal eur = rates.toEurPivot(amount, currency);
        return new Assessment(amount, currency, eur, eur.compareTo(THRESHOLD_EUR) > 0);
    }

    /** Refuse (422) une valeur élevée sans case « risque de saisie douanière » cochée. */
    public void requireAcknowledgement(Assessment assessment, Boolean acknowledged) {
        if (assessment != null && assessment.highValue() && !Boolean.TRUE.equals(acknowledged)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "customs-risk-not-acknowledged", "problem.customs-risk-not-acknowledged");
        }
    }
}
