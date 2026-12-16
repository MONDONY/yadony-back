package com.yadony.api.matching;

import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Espèces à la livraison : montant que le destinataire remet au voyageur")
class CashOnDeliveryTest {

    private static BidEntity bid(ParcelKind kind, PaymentMethod method, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setParcelKind(kind);
        bid.setPaymentMethod(method);
        bid.setStatus(status);
        bid.setCurrency("EUR");
        bid.setNegotiatedGrossEur(new BigDecimal("44.80"));
        return bid;
    }

    @ParameterizedTest
    @EnumSource(value = BidStatus.class, names = {"ACCEPTED", "HANDED_OVER", "IN_TRANSIT", "ARRIVED"})
    @DisplayName("commande en ligne en espèces, acceptée et pas livrée : prix accordé, frais compris, devise du trajet")
    void dueIsTheAgreedGrossInTheTripCurrency(BidStatus status) {
        BidEntity bid = bid(ParcelKind.SHOPPING, PaymentMethod.CASH, status);

        assertThat(CashOnDelivery.applies(bid)).isTrue();
        assertThat(CashOnDelivery.due(bid)).hasValueSatisfying(due -> {
            assertThat(due.amount()).isEqualByComparingTo("44.80");
            assertThat(due.currency()).isEqualTo("EUR");
        });
    }

    @Test
    @DisplayName("rien à encaisser : colis ordinaire en espèces, commande payée en ligne, accord à confirmer, livré, sans prix")
    void nothingDueForOrdinaryCashCardOrDelivered() {
        assertThat(CashOnDelivery.applies(bid(ParcelKind.STANDARD, PaymentMethod.CASH, BidStatus.ACCEPTED))).isFalse();
        assertThat(CashOnDelivery.due(bid(ParcelKind.STANDARD, PaymentMethod.CASH, BidStatus.ACCEPTED))).isEmpty();
        assertThat(CashOnDelivery.applies(bid(ParcelKind.SHOPPING, PaymentMethod.STRIPE, BidStatus.ACCEPTED)))
                .isFalse();
        assertThat(CashOnDelivery.due(bid(ParcelKind.SHOPPING, PaymentMethod.STRIPE, BidStatus.IN_TRANSIT))).isEmpty();
        assertThat(CashOnDelivery.due(bid(ParcelKind.SHOPPING, PaymentMethod.CASH, BidStatus.COMPLETED))).isEmpty();
        assertThat(CashOnDelivery.due(bid(ParcelKind.SHOPPING, PaymentMethod.CASH, BidStatus.PENDING))).isEmpty();
        BidEntity withoutPrice = bid(ParcelKind.SHOPPING, PaymentMethod.CASH, BidStatus.ACCEPTED);
        withoutPrice.setNegotiatedGrossEur(null);
        assertThat(CashOnDelivery.due(withoutPrice)).isEmpty();
        assertThat(CashOnDelivery.applies(null)).isFalse();
    }
}
