package com.yadony.api.matching;

import com.yadony.api.common.customs.CustomsValuePolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Signature douane posée sur un bid : l'app montre l'avertissement de saisie quelle que soit la valeur,
 * la case cochée est donc enregistrée à toute valeur. Au-delà de 500 €, la signature est toujours posée
 * (la politique l'a déjà exigée avant).
 */
class BidParcelValueTest {

    private static final LocalDateTime SIGNED_AT = LocalDateTime.of(2026, 12, 10, 9, 0);

    private static CustomsValuePolicy.Assessment assessment(String amount, String eur, boolean high) {
        return new CustomsValuePolicy.Assessment(new BigDecimal(amount), "EUR", new BigDecimal(eur), high);
    }

    @Test
    @DisplayName("20 €, case cochée → signature enregistrée")
    void apply_lowValueWithAck_recordsSignature() {
        BidEntity bid = new BidEntity();

        BidParcelValue.apply(bid, assessment("20", "20.0000", false), true, SIGNED_AT);

        assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("20");
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isEqualTo(SIGNED_AT);
    }

    @Test
    @DisplayName("20 € sans case (ancienne app) → valeur posée, pas de signature")
    void apply_lowValueWithoutAck_noSignature() {
        BidEntity bid = new BidEntity();
        bid.setCustomsRiskAcknowledgedAt(SIGNED_AT);

        BidParcelValue.apply(bid, assessment("20", "20.0000", false), null, SIGNED_AT);

        assertThat(bid.getParcelValueEur()).isEqualByComparingTo("20.0000");
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
    }

    @Test
    @DisplayName("au-delà de 500 € → signature posée")
    void apply_highValue_recordsSignature() {
        BidEntity bid = new BidEntity();

        BidParcelValue.apply(bid, assessment("750", "750.0000", true), true, SIGNED_AT);

        assertThat(bid.getCustomsRiskAcknowledgedAt()).isEqualTo(SIGNED_AT);
    }

    @Test
    @DisplayName("sans valeur (ancienne app) → quatre champs remis à null")
    void apply_noAssessment_clearsFields() {
        BidEntity bid = new BidEntity();
        bid.setCustomsRiskAcknowledgedAt(SIGNED_AT);

        BidParcelValue.apply(bid, null, true, SIGNED_AT);

        assertThat(bid.getParcelValueAmount()).isNull();
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
    }
}
