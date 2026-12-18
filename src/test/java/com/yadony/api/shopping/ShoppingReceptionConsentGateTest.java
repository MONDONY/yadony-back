package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.ParcelKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Garde de l'accord de réception ({@code requireReceptionConsent}) et lieu de remise d'un colis achat en ligne. */
@DisplayName("Garde de l'accord de réception d'un colis achat en ligne")
class ShoppingReceptionConsentGateTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingViewService viewService = mock(ShoppingViewService.class);
    private final ShoppingGateAdapter gate =
            new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true), parcels,
                    mock(ShoppingParcelItemRepository.class), viewService, mock(ShoppingMerchantCatalog.class),
                    uid -> true);

    private static BidEntity bid(ParcelKind kind) {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setParcelKind(kind);
        return bid;
    }

    private ShoppingParcelEntity parcel(BidEntity bid, LocalDateTime consentAt) {
        ShoppingParcelEntity parcel = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        parcel.setConsentAt(consentAt);
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(parcel));
        return parcel;
    }

    @Test
    @DisplayName("colis ordinaire : aucun contrôle, la fiche n'est même pas lue")
    void standardBidIsNeverChecked() {
        assertThatCode(() -> gate.requireReceptionConsent(bid(ParcelKind.STANDARD))).doesNotThrowAnyException();

        verifyNoInteractions(parcels);
    }

    @Test
    @DisplayName("colis shopping sans accord : 422 shopping-reception-consent-required")
    void shoppingWithoutConsentIsRefused() {
        BidEntity bid = bid(ParcelKind.SHOPPING);
        parcel(bid, null);

        assertThatThrownBy(() -> gate.requireReceptionConsent(bid))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("shopping-reception-consent-required");
                });
    }

    @Test
    @DisplayName("colis shopping sans fiche : refusé aussi")
    void shoppingWithoutParcelRowIsRefused() {
        BidEntity bid = bid(ParcelKind.SHOPPING);
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> gate.requireReceptionConsent(bid))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    @DisplayName("colis shopping avec accord : passe")
    void shoppingWithConsentPasses() {
        BidEntity bid = bid(ParcelKind.SHOPPING);
        parcel(bid, LocalDateTime.now());

        assertThatCode(() -> gate.requireReceptionConsent(bid)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("acceptation : colis ordinaire garde le lieu de remise du trajet, colis shopping n'en a aucun")
    void handoverLocationIsKeptOnlyForStandardParcels() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setPickupAddressLabel("Aéroport CDG");
        LocalDateTime deadline = LocalDateTime.now().plusDays(4);
        trip.setHandoverDeadline(deadline);
        BidEntity standard = bid(ParcelKind.STANDARD);
        BidEntity shopping = bid(ParcelKind.SHOPPING);

        standard.applyHandoverFrom(trip);
        shopping.applyHandoverFrom(trip);

        assertThat(standard.getHandoverLocation()).isEqualTo("Aéroport CDG");
        assertThat(shopping.getHandoverLocation()).isNull();
        assertThat(standard.getHandoverDeadline()).isEqualTo(deadline);
        assertThat(shopping.getHandoverDeadline()).isEqualTo(deadline);
    }

    @Test
    @DisplayName("fiche : un colis ordinaire n'a jamais de vue et n'interroge rien")
    void standardParcelHasNoView() {
        assertThat(gate.viewFor(bid(ParcelKind.STANDARD), true, false, true)).isEmpty();

        verifyNoInteractions(viewService);
    }

    @Test
    @DisplayName("fiche : un colis shopping passe par le service de vue avec le rôle de l'appelant")
    void shoppingParcelDelegatesToTheViewService() {
        BidEntity bid = bid(ParcelKind.SHOPPING);
        var view = new com.yadony.api.matching.dto.ShoppingView("CONSENTED", null, "Zara", LocalDate.now(), true,
                null, java.util.List.of(), null, null, null, false, "https://www.zara.com/fr/cart", null,
                java.util.List.of());
        when(viewService.viewFor(bid, true, false, false)).thenReturn(Optional.of(view));

        assertThat(gate.viewFor(bid, true, false, false)).contains(view);
    }
}
