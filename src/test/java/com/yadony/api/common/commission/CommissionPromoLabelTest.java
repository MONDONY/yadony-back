package com.yadony.api.common.commission;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.promo.PromoDiscount;
import com.yadony.api.promo.PromoDiscountKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CommissionPromoLabel — libellé du code promo d'un devis")
class CommissionPromoLabelTest {

    /** Grille 5 % partout, minimum 1 € : le minimum rogne la remise des petits nets. */
    private static final CommissionGrid GRID = new CommissionGrid(
            UUID.randomUUID(), LocalDateTime.of(2026, 11, 1, 0, 0),
            List.of(new CommissionTier(new BigDecimal("0"), new BigDecimal("0.05"))),
            Map.of(SupportedCurrency.EUR, new BigDecimal("1.00")));

    private static String label(PromoDiscount promo, String net) {
        CommissionReductions with = new CommissionReductions(null, promo, null);
        BigDecimal n = new BigDecimal(net);
        CommissionResult base = CommissionCalculator.compute(n, SupportedCurrency.EUR, GRID, with.withoutPromo());
        CommissionResult result = CommissionCalculator.compute(n, SupportedCurrency.EUR, GRID, with);
        return CommissionPromoLabel.of(TestMessages.fr(), "merci", promo.kind(), base, result);
    }

    @ParameterizedTest(name = "net {0} € : {1} % des frais")
    @CsvSource({"100.00,80", "50.00,60", "22.00,9"})
    @DisplayName("COMMISSION_PERCENT : la part des frais réellement économisée, minimum compris, arrondie vers le bas")
    void feeCode_labelsTheShareOfFeesActuallySaved(String net, int expected) {
        assertThat(label(PromoDiscount.commissionPercent(new BigDecimal("0.80")), net))
                .isEqualTo("Code MERCI : " + expected + " % de réduction sur les frais Yadony");
    }

    @Test
    @DisplayName("COMMISSION_PERCENT : le minimum annule tout le gain, pas de libellé")
    void feeCode_withoutEffect_hasNoLabel() {
        assertThat(label(PromoDiscount.commissionPercent(new BigDecimal("0.80")), "20.00")).isNull();
    }

    @Test
    @DisplayName("COMMISSION_PERCENT en anglais")
    void feeCode_english() {
        CommissionReductions with = new CommissionReductions(null,
                PromoDiscount.commissionPercent(new BigDecimal("0.80")), null);
        BigDecimal net = new BigDecimal("100.00");
        CommissionResult base = CommissionCalculator.compute(net, SupportedCurrency.EUR, GRID, with.withoutPromo());
        CommissionResult result = CommissionCalculator.compute(net, SupportedCurrency.EUR, GRID, with);

        assertThat(CommissionPromoLabel.of(TestMessages.en(), "merci", PromoDiscountKind.COMMISSION_PERCENT, base,
                result)).isEqualTo("Code MERCI: 80% off Yadony fees");
    }

    @Test
    @DisplayName("PRICE_PERCENT et COMMISSION_POINTS : libellé inchangé (points de commission rapportés au net)")
    void otherKinds_keepTheHistoricalLabel() {
        // Net 100 € : commission de base 5,00 ; 2 points en moins donnent 3,00, soit 2 % du net.
        assertThat(label(PromoDiscount.points(new BigDecimal("0.02")), "100.00"))
                .isEqualTo("Code MERCI : 2 % de réduction");
        assertThat(label(PromoDiscount.pricePercent(new BigDecimal("0.02")), "100.00"))
                .isEqualTo("Code MERCI : 2 % de réduction");
    }

    @ParameterizedTest(name = "taux {0} vers {1} : {2} %")
    @CsvSource({"0.05,0.01,80", "0.05,0.025,50", "0.10,0.0999,0"})
    @DisplayName("ofRates (chemin sans grille) : COMMISSION_PERCENT en part du taux, arrondie vers le bas")
    void ofRates_feeCode(String base, String fin, int expected) {
        assertThat(CommissionPromoLabel.ofRates(TestMessages.fr(), "merci", PromoDiscountKind.COMMISSION_PERCENT,
                new BigDecimal(base), new BigDecimal(fin)))
                .isEqualTo("Code MERCI : " + expected + " % de réduction sur les frais Yadony");
    }

    @Test
    @DisplayName("ofRates : les deux autres types gardent les points de commission")
    void ofRates_otherKinds() {
        assertThat(CommissionPromoLabel.ofRates(TestMessages.fr(), "merci", PromoDiscountKind.COMMISSION_POINTS,
                new BigDecimal("0.12"), new BigDecimal("0.06"))).isEqualTo("Code MERCI : 6 % de réduction");
        assertThat(CommissionPromoLabel.ofRates(TestMessages.fr(), "merci", null,
                new BigDecimal("0.12"), new BigDecimal("0.06"))).isEqualTo("Code MERCI : 6 % de réduction");
    }

    @Test
    @DisplayName("ofRates : taux de base nul, pas de division par zéro")
    void ofRates_zeroBase() {
        assertThat(CommissionPromoLabel.ofRates(TestMessages.fr(), "merci", PromoDiscountKind.COMMISSION_PERCENT,
                BigDecimal.ZERO, BigDecimal.ZERO)).isEqualTo("Code MERCI : 0 % de réduction sur les frais Yadony");
    }
}
