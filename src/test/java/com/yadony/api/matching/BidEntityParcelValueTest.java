package com.yadony.api.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class BidEntityParcelValueTest {

    @Test
    void valeurDuColisEtSignatureDouaneFontLAllerRetour() {
        BidEntity bid = new BidEntity();
        LocalDateTime signeLe = LocalDateTime.of(2026, 12, 1, 10, 30);

        bid.setParcelValueAmount(new BigDecimal("250.50"));
        bid.setParcelValueCurrency("EUR");
        bid.setParcelValueEur(new BigDecimal("250.5000"));
        bid.setCustomsRiskAcknowledgedAt(signeLe);

        assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("250.50");
        assertThat(bid.getParcelValueCurrency()).isEqualTo("EUR");
        assertThat(bid.getParcelValueEur()).isEqualByComparingTo("250.5000");
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isEqualTo(signeLe);
    }

    @Test
    void parDefautLesQuatreChampsSontNuls() {
        BidEntity bid = new BidEntity();

        assertThat(bid.getParcelValueAmount()).isNull();
        assertThat(bid.getParcelValueCurrency()).isNull();
        assertThat(bid.getParcelValueEur()).isNull();
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
    }
}
