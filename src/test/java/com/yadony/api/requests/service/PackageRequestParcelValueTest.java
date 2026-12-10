package com.yadony.api.requests.service;

import com.yadony.api.common.customs.CustomsValuePolicy;
import com.yadony.api.requests.entity.PackageRequestEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Écriture de la valeur du colis sur une demande d'envoi, et relecture du verdict enregistré à la
 * publication. La décision (seuil de 500 €) reste dans {@link CustomsValuePolicy}.
 */
@DisplayName("Valeur du colis sur une demande d'envoi : écriture et verdict enregistré")
class PackageRequestParcelValueTest {

    private static final LocalDateTime SIGNED_AT = LocalDateTime.of(2026, 12, 1, 10, 30);

    private static CustomsValuePolicy.Assessment assessment(String amount, String currency, String eur, boolean high) {
        return new CustomsValuePolicy.Assessment(new BigDecimal(amount), currency, new BigDecimal(eur), high);
    }

    private static PackageRequestEntity signedRequest() {
        PackageRequestEntity e = new PackageRequestEntity();
        e.setParcelValueAmount(new BigDecimal("900"));
        e.setParcelValueCurrency("EUR");
        e.setParcelValueEur(new BigDecimal("900.0000"));
        e.setCustomsRiskAcknowledgedAt(SIGNED_AT.minusDays(1));
        return e;
    }

    @Test
    @DisplayName("au-delà de 500 €, case cochée → quatre champs posés, signature à l'heure donnée")
    void apply_highValueWithAck_setsFourFieldsAndSignature() {
        PackageRequestEntity e = new PackageRequestEntity();

        PackageRequestParcelValue.apply(e, assessment("400000", "XOF", "609.7961", true), true, SIGNED_AT);

        assertThat(e.getParcelValueAmount()).isEqualByComparingTo("400000");
        assertThat(e.getParcelValueCurrency()).isEqualTo("XOF");
        assertThat(e.getParcelValueEur()).isEqualByComparingTo("609.7961");
        assertThat(e.getCustomsRiskAcknowledgedAt()).isEqualTo(SIGNED_AT);
    }

    @Test
    @DisplayName("au-delà de 500 € sans case (brouillon) → valeur posée, signature précédente effacée")
    void apply_highValueWithoutAck_keepsValueWithoutSignature() {
        for (Boolean acknowledged : Arrays.asList(null, Boolean.FALSE)) {
            PackageRequestEntity e = signedRequest();

            PackageRequestParcelValue.apply(e, assessment("750", "EUR", "750.0000", true), acknowledged, SIGNED_AT);

            assertThat(e.getParcelValueAmount()).isEqualByComparingTo("750");
            assertThat(e.getParcelValueEur()).isEqualByComparingTo("750.0000");
            assertThat(e.getCustomsRiskAcknowledgedAt()).isNull();
        }
    }

    @Test
    @DisplayName("500 € et moins, case cochée → signature enregistrée (avertissement montré à toute valeur)")
    void apply_valueAtOrBelowThresholdWithAck_recordsSignature() {
        PackageRequestEntity e = new PackageRequestEntity();

        PackageRequestParcelValue.apply(e, assessment("20", "EUR", "20.0000", false), true, SIGNED_AT);

        assertThat(e.getParcelValueAmount()).isEqualByComparingTo("20");
        assertThat(e.getParcelValueEur()).isEqualByComparingTo("20.0000");
        assertThat(e.getCustomsRiskAcknowledgedAt()).isEqualTo(SIGNED_AT);
    }

    @Test
    @DisplayName("500 € et moins sans case (ancienne app) → valeur posée, signature précédente effacée")
    void apply_valueAtOrBelowThresholdWithoutAck_clearsSignature() {
        PackageRequestEntity e = signedRequest();

        PackageRequestParcelValue.apply(e, assessment("500", "EUR", "500.0000", false), null, SIGNED_AT);

        assertThat(e.getParcelValueAmount()).isEqualByComparingTo("500");
        assertThat(e.getParcelValueCurrency()).isEqualTo("EUR");
        assertThat(e.getParcelValueEur()).isEqualByComparingTo("500.0000");
        assertThat(e.getCustomsRiskAcknowledgedAt()).isNull();
    }

    @Test
    @DisplayName("sans évaluation (ancienne app) → quatre champs remis à null")
    void apply_noAssessment_clearsFourFields() {
        PackageRequestEntity e = signedRequest();

        PackageRequestParcelValue.apply(e, null, true, SIGNED_AT);

        assertThat(e.getParcelValueAmount()).isNull();
        assertThat(e.getParcelValueCurrency()).isNull();
        assertThat(e.getParcelValueEur()).isNull();
        assertThat(e.getCustomsRiskAcknowledgedAt()).isNull();
    }

    @Test
    @DisplayName("verdict enregistré : relu sur l'équivalent euros stocké, sans conversion")
    void stored_rebuildsVerdictFromStoredEur() {
        PackageRequestEntity e = new PackageRequestEntity();
        e.setParcelValueAmount(new BigDecimal("400000"));
        e.setParcelValueCurrency("XOF");
        e.setParcelValueEur(new BigDecimal("609.7961"));

        CustomsValuePolicy.Assessment high = PackageRequestParcelValue.stored(e);

        assertThat(high.amount()).isEqualByComparingTo("400000");
        assertThat(high.currency()).isEqualTo("XOF");
        assertThat(high.eur()).isEqualByComparingTo("609.7961");
        assertThat(high.highValue()).isTrue();

        e.setParcelValueEur(new BigDecimal("500.0000"));
        assertThat(PackageRequestParcelValue.stored(e).highValue()).isFalse();
    }

    @Test
    @DisplayName("verdict enregistré d'une demande sans valeur → null (rien à signer)")
    void stored_noValue_returnsNull() {
        assertThat(PackageRequestParcelValue.stored(new PackageRequestEntity())).isNull();
    }

    @Test
    @DisplayName("pastille « > 500 € » : strictement au-dessus du seuil, jamais sans valeur")
    void isHighValue_strictlyAboveThreshold() {
        assertThat(PackageRequestParcelValue.isHighValue(null)).isFalse();
        assertThat(PackageRequestParcelValue.isHighValue(new BigDecimal("500.0000"))).isFalse();
        assertThat(PackageRequestParcelValue.isHighValue(new BigDecimal("500.0001"))).isTrue();
    }
}
