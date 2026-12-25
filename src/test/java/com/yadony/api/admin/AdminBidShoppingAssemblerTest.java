package com.yadony.api.admin;

import com.yadony.api.admin.dto.AdminBidShoppingResponse;
import com.yadony.api.admin.dto.AdminBidShoppingResponse.AddressStatus;
import com.yadony.api.admin.dto.AdminBidShoppingResponse.CaptureStatus;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.ShoppingOrderEntity;
import com.yadony.api.shopping.ShoppingOrderRepository;
import com.yadony.api.shopping.ShoppingParcelEntity;
import com.yadony.api.shopping.ShoppingParcelItemEntity;
import com.yadony.api.shopping.ShoppingParcelItemRepository;
import com.yadony.api.shopping.ShoppingParcelRepository;
import com.yadony.api.shopping.ShoppingParcelState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** Fiche colis de l'admin, achat en ligne : ce que le support voit, et ce qui reste masqué sans USER_VIEW. */
class AdminBidShoppingAssemblerTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 22, 17, 10);
    private static final AdminBidDetailAssembler.Access SUPPORT = AdminBidDetailAssembler.Access.ALL;
    /** Tout sauf USER_VIEW. */
    private static final AdminBidDetailAssembler.Access NO_PERSONAL_DATA =
            new AdminBidDetailAssembler.Access(true, false, true, true, true);

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingParcelItemRepository items = mock(ShoppingParcelItemRepository.class);
    private final ShoppingOrderRepository orders = mock(ShoppingOrderRepository.class);
    private final StorageService storage = mock(StorageService.class);
    private final AdminBidShoppingAssembler assembler =
            new AdminBidShoppingAssembler(parcels, items, orders, storage);
    private final UUID bidId = UUID.randomUUID();
    private final BidEntity bid = new BidEntity();
    private final ShoppingParcelEntity parcel =
            new ShoppingParcelEntity(bidId, "Zara", LocalDate.of(2026, 12, 31));

    @BeforeEach
    void setUp() {
        setField(bid, "id", bidId);
        bid.setParcelKind(ParcelKind.SHOPPING);
        parcel.setMerchantCode("zara");
        parcel.setState(ShoppingParcelState.CONSENTED);
        parcel.setConsentAt(T0);
        parcel.setReceptionStreet("12 rue des Lilas");
        parcel.setReceptionPostalCode("75019");
        parcel.setReceptionCity("Paris");
        parcel.setReceptionCountry("FR");
        parcel.setReceptionRecipientName("Fatou Sylla");
        parcel.setReceptionPhone("+33612345678");
        when(parcels.findByBidId(bidId)).thenReturn(Optional.of(parcel));
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of());
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/" + call.getArgument(0));
    }

    private ShoppingOrderEntity order(String number, String captureKey) {
        ShoppingOrderEntity order = new ShoppingOrderEntity(bidId, number, new BigDecimal("75.90"), "EUR");
        setField(order, "id", UUID.randomUUID());
        setField(order, "createdAt", T0.plusDays(2));
        order.setCaptureKey(captureKey);
        return order;
    }

    @Test
    @DisplayName("colis ordinaire : aucun bloc, aucune lecture ; colis Shopping sans fiche : aucun bloc")
    void ordinaryParcelHasNoBlock() {
        bid.setParcelKind(ParcelKind.STANDARD);
        assertThat(assembler.shoppingOf(bid, SUPPORT)).isNull();
        verifyNoInteractions(parcels, items, orders, storage);

        bid.setParcelKind(ParcelKind.SHOPPING);
        when(parcels.findByBidId(bidId)).thenReturn(Optional.empty());
        assertThat(assembler.shoppingOf(bid, SUPPORT)).isNull();
    }

    @Test
    @DisplayName("boutique, articles, commandes et adresse pour qui peut voir les fiches utilisateur")
    void supportSeesTheWholePurchase() {
        ShoppingParcelItemEntity item = new ShoppingParcelItemEntity(bidId, 0, "Robe longue plissée",
                "https://www.zara.com/fr/robe.html");
        item.setQuantity(2);
        item.setOptions("M");
        item.setPriceAmount(new BigDecimal("39.95"));
        item.setPriceCurrency("EUR");
        item.setImageKey("bids/x/robe.jpg");
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(item));
        ShoppingOrderEntity named = order("ZR48201937", "bids/x/merci.jpg");
        named.setTrackingUrl("https://suivi.test/zr");
        named.setExpectedDeliveryDate(LocalDate.of(2026, 12, 30));
        ShoppingOrderEntity bare = order(null, null);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(named, bare));
        parcel.setCartUrl("https://www.zara.com/cart");
        parcel.setCartCaptureKey("bids/x/panier.jpg");
        parcel.setAddressRevealedAt(T0.plusMinutes(5));

        AdminBidShoppingResponse view = assembler.shoppingOf(bid, SUPPORT);

        assertThat(view.state()).isEqualTo("CONSENTED");
        assertThat(view.merchantName()).isEqualTo("Zara");
        assertThat(view.merchantCode()).isEqualTo("zara");
        assertThat(view.expectedDeliveryDate()).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(view.consentAt()).isEqualTo(T0);
        assertThat(view.addressStatus()).isEqualTo(AddressStatus.VISIBLE);
        assertThat(view.address().street()).isEqualTo("12 rue des Lilas");
        assertThat(view.address().recipientName()).isEqualTo("Fatou Sylla");
        assertThat(view.address().phone()).isEqualTo("+33612345678");
        assertThat(view.addressRevealedAt()).isEqualTo(T0.plusMinutes(5));
        assertThat(view.cartUrl()).isEqualTo("https://www.zara.com/cart");
        assertThat(view.cartCapture()).isEqualTo(new AdminBidShoppingResponse.Capture(CaptureStatus.AVAILABLE,
                "https://r2.test/bids/x/panier.jpg"));
        assertThat(view.items()).singleElement().satisfies(i -> {
            assertThat(i.name()).isEqualTo("Robe longue plissée");
            assertThat(i.quantity()).isEqualTo(2);
            assertThat(i.options()).isEqualTo("M");
            assertThat(i.priceAmount()).isEqualByComparingTo("39.95");
            assertThat(i.imageUrl()).isEqualTo("https://r2.test/bids/x/robe.jpg");
        });
        assertThat(view.orders()).hasSize(2);
        assertThat(view.orders().get(0).orderNumber()).isEqualTo("ZR48201937");
        assertThat(view.orders().get(0).orderedAt()).isEqualTo(T0.plusDays(2));
        assertThat(view.orders().get(0).trackingUrl()).isEqualTo("https://suivi.test/zr");
        assertThat(view.orders().get(0).trackingMasked()).isFalse();
        assertThat(view.toString()).as("ni adresse ni lien signé dans un journal")
                .doesNotContain("Lilas").doesNotContain("Sylla").doesNotContain("r2.test");
        assertThat(view.orders().get(0).capture().status()).isEqualTo(CaptureStatus.AVAILABLE);
        assertThat(view.orders().get(1).orderNumber()).as("pas encore donné").isNull();
        assertThat(view.orders().get(1).capture().status()).isEqualTo(CaptureStatus.NONE);
        assertThat(view.reception()).isNull();
        assertThat(view.deferral()).isNull();
        assertThat(view.stray()).isNull();
    }

    @Test
    @DisplayName("sans USER_VIEW : ni adresse, ni captures, jamais signées ; leur existence se dit")
    void withoutPersonalDataRightNothingPersonalLeaves() {
        parcel.setCartCaptureKey("bids/x/panier.jpg");
        ShoppingOrderEntity followed = order("ZR1", "bids/x/merci.jpg");
        followed.setTrackingUrl("https://suivi.test/zr?codePostal=75019");
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(followed, order("ZR2", null)));

        AdminBidShoppingResponse view = assembler.shoppingOf(bid, NO_PERSONAL_DATA);

        assertThat(view.addressStatus()).isEqualTo(AddressStatus.MASKED);
        assertThat(view.address()).isNull();
        assertThat(view.cartCapture()).isEqualTo(new AdminBidShoppingResponse.Capture(CaptureStatus.MASKED, null));
        assertThat(view.orders().get(0).capture())
                .isEqualTo(new AdminBidShoppingResponse.Capture(CaptureStatus.MASKED, null));
        // La page du transporteur montre souvent la ville ou le nom de celui qui reçoit.
        assertThat(view.orders().get(0).trackingUrl()).isNull();
        assertThat(view.orders().get(0).trackingMasked()).isTrue();
        assertThat(view.orders().get(1).trackingMasked()).as("aucun lien : rien à masquer").isFalse();
        verify(storage, never()).generatePresignedUrl(anyString(), any(Duration.class));
        assertThat(view.toString()).doesNotContain("Lilas").doesNotContain("Sylla").doesNotContain("merci.jpg");
    }

    @Test
    @DisplayName("adresse pas encore donnée, puis effacée avec le compte du voyageur : jamais dite « masquée »")
    void missingAddressIsNotCalledMasked() {
        parcel.setReceptionStreet(null);
        parcel.setReceptionCity(null);
        assertThat(assembler.shoppingOf(bid, NO_PERSONAL_DATA).addressStatus()).isEqualTo(AddressStatus.ERASED);
        assertThat(assembler.shoppingOf(bid, SUPPORT).addressStatus()).isEqualTo(AddressStatus.ERASED);

        parcel.setConsentAt(null);
        assertThat(assembler.shoppingOf(bid, NO_PERSONAL_DATA).addressStatus()).isEqualTo(AddressStatus.NOT_GIVEN);
        assertThat(assembler.shoppingOf(bid, SUPPORT).address()).isNull();
    }

    @Test
    @DisplayName("problème signalé : motif, commentaire et photos visibles, même sans USER_VIEW")
    void reportedProblemIsVisible() {
        parcel.setState(ShoppingParcelState.PROBLEM);
        parcel.setReceivedAt(T0.plusDays(8));
        parcel.setReceivedConform(false);
        parcel.setReceivedWeightKg(new BigDecimal("1.50"));
        parcel.setProblemReason("MISSING_OR_DIFFERENT");
        parcel.setProblemComment("Il n'y a que la robe dans le carton.");
        parcel.setReceivedPhotoKeys("tracking/x/1.jpg, tracking/x/2.jpg");

        AdminBidShoppingResponse.Reception reception = assembler.shoppingOf(bid, NO_PERSONAL_DATA).reception();

        assertThat(reception.conform()).isFalse();
        assertThat(reception.receivedAt()).isEqualTo(T0.plusDays(8));
        assertThat(reception.weightKg()).isEqualByComparingTo("1.5");
        assertThat(reception.problemReason()).isEqualTo("MISSING_OR_DIFFERENT");
        assertThat(reception.problemComment()).isEqualTo("Il n'y a que la robe dans le carton.");
        assertThat(reception.photoUrls())
                .containsExactly("https://r2.test/tracking/x/1.jpg", "https://r2.test/tracking/x/2.jpg");
        assertThat(reception.photosPurged()).isFalse();
    }

    @Test
    @DisplayName("photos et captures effacées après leur durée de conservation : dit, jamais signées")
    void purgedMediaAreSaidPurged() {
        parcel.setReceivedAt(T0);
        parcel.setReceivedConform(true);
        parcel.setReceivedPhotoKeys("tracking/x/1.jpg");
        parcel.setPhotosPurgedAt(T0.plusDays(90));
        parcel.setCartCaptureKey("bids/x/panier.jpg");
        parcel.setCartCapturePurgedAt(T0.plusDays(90));
        ShoppingOrderEntity order = order("ZR1", "bids/x/merci.jpg");
        order.setCapturePurgedAt(T0.plusDays(90));
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(order));
        ShoppingParcelItemEntity item = new ShoppingParcelItemEntity(bidId, 0, "Robe", "https://www.zara.com/r");
        item.setImageKey("bids/x/robe.jpg");
        item.setImagePurgedAt(T0.plusDays(90));
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(item));

        AdminBidShoppingResponse view = assembler.shoppingOf(bid, SUPPORT);

        assertThat(view.reception().photoUrls()).isEmpty();
        assertThat(view.reception().photosPurged()).isTrue();
        assertThat(view.cartCapture().status()).isEqualTo(CaptureStatus.PURGED);
        assertThat(view.orders().get(0).capture().status()).isEqualTo(CaptureStatus.PURGED);
        assertThat(view.items().get(0).imageUrl()).isNull();
        verify(storage, never()).generatePresignedUrl(anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("resté à quai, puis ajouté à un autre voyage : le report reste raconté")
    void deferralIsKept() {
        parcel.setDeferredAt(T0.plusDays(10));
        parcel.setDeferralCount(1);
        parcel.setWaitNextTripAt(T0.plusDays(11));
        assertThat(assembler.shoppingOf(bid, SUPPORT).deferral()).isEqualTo(
                new AdminBidShoppingResponse.Deferral(T0.plusDays(10), 1, T0.plusDays(11)));

        parcel.setDeferredAt(null);
        parcel.setWaitNextTripAt(null);
        assertThat(assembler.shoppingOf(bid, SUPPORT).deferral())
                .isEqualTo(new AdminBidShoppingResponse.Deferral(null, 1, null));
    }

    @Test
    @DisplayName("carton arrivé après l'annulation : date, mot du voyageur et photos")
    void strayArrivalIsShown() {
        parcel.setStrayArrivalAt(T0.plusDays(20));
        parcel.setStrayComment("Arrivé ce matin");
        parcel.setStrayPhotoKeys("tracking/x/9.jpg");

        AdminBidShoppingResponse.Stray stray = assembler.shoppingOf(bid, SUPPORT).stray();

        assertThat(stray.arrivedAt()).isEqualTo(T0.plusDays(20));
        assertThat(stray.comment()).isEqualTo("Arrivé ce matin");
        assertThat(stray.photoUrls()).containsExactly("https://r2.test/tracking/x/9.jpg");

        parcel.setStrayPhotosPurgedAt(T0.plusDays(200));
        assertThat(assembler.shoppingOf(bid, SUPPORT).stray().photosPurged()).isTrue();
        assertThat(assembler.shoppingOf(bid, SUPPORT).stray().photoUrls()).isEmpty();
    }
}
