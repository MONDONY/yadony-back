package com.yadony.api.shopping;

import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.shopping.dto.ReceptionConsentRequest;
import com.yadony.api.shopping.dto.ReceptionRequest;
import com.yadony.api.shopping.dto.ShoppingOrderRequest;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.TrackingEventRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Saisies libres et dates d'un colis achat en ligne contrôlées avant toute écriture, sans base : textes montrés à
 * l'autre partie nettoyés comme le nom d'un article (D5), photos de la dernière réception toujours gardées (D9), date de
 * livraison d'une commande bornée (D10). Jamais un 500 de la base pour une saisie.
 */
@DisplayName("Achat en ligne : textes libres, photos de réception et date d'une commande")
class ShoppingServiceInputsTest {

    /** 17/12/2026 à 23:30 UTC, déjà le 18 à Paris : la date du jour se lit en UTC. */
    private static final Instant NOW = Instant.parse("2026-12-17T23:30:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 17);

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingOrderRepository orders = mock(ShoppingOrderRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final ShoppingService service = new ShoppingService(parcels, orders, bids, announcements, users,
            mock(PickupAddressRepository.class), audit, mock(ApplicationEventPublisher.class),
            mock(ParcelTransitions.class), mock(TrackingEventRepository.class));

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private BidEntity bid;
    private ShoppingParcelEntity parcel;

    @BeforeEach
    void setUp() {
        service.setClock(Clock.fixed(NOW, ZoneId.of("Europe/Paris")));
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(UUID.randomUUID());
        bid.setSenderId(senderId);
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTravelerId(travelerId);
        trip.setStatus(AnnouncementStatus.ACTIVE);
        trip.setDepartureDate(TODAY.plusDays(10));
        parcel = new ShoppingParcelEntity(bidId, "Zara", TODAY.plusDays(3));

        when(users.findIdByFirebaseUid("sender")).thenReturn(Optional.of(senderId));
        when(users.findIdByFirebaseUid("traveler")).thenReturn(Optional.of(travelerId));
        when(bids.findByIdForUpdate(bidId)).thenReturn(Optional.of(bid));
        when(announcements.findById(bid.getAnnouncementId())).thenReturn(Optional.of(trip));
        when(parcels.findByBidId(bidId)).thenReturn(Optional.of(parcel));
        when(orders.save(any(ShoppingOrderEntity.class))).thenAnswer(call -> {
            ShoppingOrderEntity order = call.getArgument(0);
            ReflectionTestUtils.setField(order, "id", UUID.randomUUID());
            return order;
        });
    }

    private static void assertRefusal(ThrowingCallable call, String code, String field) {
        assertThatThrownBy(call).as(field).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(e.getErrorCode()).isEqualTo(code);
            if (field != null) {
                assertThat(e.getProperties()).extractingByKey("violations")
                        .isEqualTo(Map.of(field, "invalid"));
            }
        });
    }

    // ── D10 : date de livraison d'une commande ──────────────────────────────

    private void acceptedForOrders() {
        bid.setStatus(BidStatus.ACCEPTED);
        parcel.setState(ShoppingParcelState.CONSENTED);
    }

    private static ShoppingOrderRequest order(String number, LocalDate expected) {
        return new ShoppingOrderRequest(number, new BigDecimal("39.90"), "EUR", expected, null, null);
    }

    @Test
    @DisplayName("D10 : date de livraison d'une commande entre il y a un an et dans deux ans (UTC), bornes comprises")
    void orderDeliveryDateIsBounded() {
        acceptedForOrders();
        for (LocalDate ok : new LocalDate[]{TODAY.minusYears(1), TODAY, TODAY.plusYears(2), null}) {
            assertThatCode(() -> service.addOrder(bidId, "sender", order("ZA-1", ok))).as(String.valueOf(ok))
                    .doesNotThrowAnyException();
        }
        for (LocalDate refused : new LocalDate[]{TODAY.minusYears(1).minusDays(1), TODAY.plusYears(2).plusDays(1),
                LocalDate.of(9999, 12, 31), LocalDate.MAX, LocalDate.MIN}) {
            assertRefusal(() -> service.addOrder(bidId, "sender", order("ZA-2", refused)), "validation",
                    "expectedDeliveryDate");
        }
        verify(orders, org.mockito.Mockito.times(4)).save(any(ShoppingOrderEntity.class));
    }

    @Test
    @DisplayName("D10 : la modification d'une commande suit les mêmes bornes, rien n'est modifié en cas de refus")
    void orderUpdateDeliveryDateIsBounded() {
        acceptedForOrders();
        UUID orderId = UUID.randomUUID();
        ShoppingOrderEntity existing = new ShoppingOrderEntity(bidId, "ZA-1", new BigDecimal("10.00"), "EUR");
        existing.setExpectedDeliveryDate(TODAY.plusDays(5));
        when(orders.findByIdAndBidId(orderId, bidId)).thenReturn(Optional.of(existing));

        assertRefusal(() -> service.updateOrder(bidId, orderId, "sender", order("ZA-1B", LocalDate.MAX)), "validation",
                "expectedDeliveryDate");
        assertThat(existing.getOrderNumber()).isEqualTo("ZA-1");
        assertThat(existing.getExpectedDeliveryDate()).isEqualTo(TODAY.plusDays(5));
        verify(orders, never()).save(any(ShoppingOrderEntity.class));
    }

    // ── D5 : textes libres montrés à l'autre partie ─────────────────────────

    @Test
    @DisplayName("D5 : numéro de commande nettoyé des caractères de format, refusé (422 validation) s'il porte un contrôle, absent s'il n'est fait que d'invisibles")
    void orderNumberIsCleaned() {
        acceptedForOrders();
        service.addOrder(bidId, "sender", order("\u202EZA-\u200B1  2\uFEFF", TODAY.plusDays(3)));
        ArgumentCaptor<ShoppingOrderEntity> saved = ArgumentCaptor.forClass(ShoppingOrderEntity.class);
        verify(orders).save(saved.capture());
        assertThat(saved.getValue().getOrderNumber()).isEqualTo("ZA-1 2");

        assertRefusal(() -> service.addOrder(bidId, "sender", order("ZA\u0000-1", TODAY)), "validation", "orderNumber");
        assertRefusal(() -> service.addOrder(bidId, "sender", order("ZA\u0007", TODAY)), "validation", "orderNumber");

        service.addOrder(bidId, "sender", order("\u200B\u202E", TODAY));
        verify(orders, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getValue().getOrderNumber()).isNull();
    }

    private ReceptionRequest problem(String comment) {
        return problem(comment, null);
    }

    private ReceptionRequest problem(String comment, Boolean weighed) {
        return new ReceptionRequest(List.of("tracking/" + bidId + "/1.jpg"), new BigDecimal("2.5"), false, "DAMAGED",
                comment, weighed);
    }

    @Test
    @DisplayName("problème signalé sans peser : aucun poids réel enregistré ; pesé ou ancienne app : enregistré")
    void problemWithoutWeighingKeepsNoWeight() {
        bid.setStatus(BidStatus.ACCEPTED);
        parcel.setState(ShoppingParcelState.CONSENTED);

        service.confirmReception(bidId, "traveler", problem(null, false));
        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.PROBLEM);
        assertThat(parcel.getReceivedWeightKg()).isNull();

        service.confirmReception(bidId, "traveler", problem(null, null));
        assertThat(parcel.getReceivedWeightKg()).isEqualByComparingTo("2.5");
    }

    @Test
    @DisplayName("D5 : commentaire d'un problème nettoyé, refusé (422 validation) s'il porte un caractère de contrôle")
    void problemCommentIsCleaned() {
        bid.setStatus(BidStatus.ACCEPTED);
        parcel.setState(ShoppingParcelState.CONSENTED);

        assertRefusal(() -> service.confirmReception(bidId, "traveler", problem("Carton\u0000 ouvert")), "validation",
                "problemComment");
        assertThat(parcel.getState()).as("rien d'écrit").isEqualTo(ShoppingParcelState.CONSENTED);

        service.confirmReception(bidId, "traveler", problem("\u202ECarton \u200Bouvert\n\nmouillé"));
        assertThat(parcel.getProblemComment()).isEqualTo("Carton ouvert mouillé");
        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.PROBLEM);
    }

    private ReceptionConsentRequest consent(String label, String street, String extra, String postalCode, String city,
                                            String recipientName) {
        return new ReceptionConsentRequest(null, label, street, extra, postalCode, city, "fr", recipientName, null, true);
    }

    @Test
    @DisplayName("D5 : adresse de réception et nom sur le colis nettoyés des caractères de format")
    void receptionAddressIsCleaned() {
        bid.setStatus(BidStatus.PENDING);

        service.recordConsent(bidId, "traveler", consent("\u202EChez moi", "12 rue\u200B des Lilas", "Bât.\uFEFF B",
                "75\u200B019", "Pa\u202Cris", "Fatou\u202E Sylla"));

        assertThat(parcel.getReceptionLabel()).isEqualTo("Chez moi");
        assertThat(parcel.getReceptionStreet()).isEqualTo("12 rue des Lilas");
        assertThat(parcel.getReceptionExtra()).isEqualTo("Bât. B");
        assertThat(parcel.getReceptionPostalCode()).isEqualTo("75019");
        assertThat(parcel.getReceptionCity()).isEqualTo("Paris");
        assertThat(parcel.getReceptionRecipientName()).isEqualTo("Fatou Sylla");
    }

    @Test
    @DisplayName("D5 : un caractère de contrôle dans un champ de l'adresse ou le nom : 422 validation sur ce champ, rien d'écrit")
    void receptionAddressControlCharactersAreRefused() {
        bid.setStatus(BidStatus.PENDING);
        String nul = "\u0000";

        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent("Chez" + nul, "12 rue des Lilas", null, "75019", "Paris", "Fatou")), "validation", "label");
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue" + nul, null, "75019", "Paris", "Fatou")), "validation", "street");
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue des Lilas", "B" + nul, "75019", "Paris", "Fatou")), "validation", "extra");
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue des Lilas", null, "750\u001B19", "Paris", "Fatou")), "validation", "postalCode");
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue des Lilas", null, "75019", "Pa" + nul + "ris", "Fatou")), "validation", "city");
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue des Lilas", null, "75019", "Paris", "Fatou" + nul)), "validation",
                "recipientName");
        assertThat(parcel.getConsentAt()).as("aucun accord enregistré").isNull();
        verify(parcels, never()).save(any(ShoppingParcelEntity.class));
    }

    @Test
    @DisplayName("D5 : rue, code postal ou ville faits seulement d'invisibles : 422 shopping-reception-address-required ; nom invisible : 422 validation")
    void invisibleOnlyFieldsAreBlank() {
        bid.setStatus(BidStatus.PENDING);

        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "\u200B\u202E", null, "75019", "Paris", "Fatou")), "shopping-reception-address-required",
                null);
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue des Lilas", null, "75019", "\uFEFF", "Fatou")),
                "shopping-reception-address-required", null);
        assertRefusal(() -> service.recordConsent(bidId, "traveler",
                consent(null, "12 rue des Lilas", null, "75019", "Paris", "\u200B")), "validation", "recipientName");
        verify(parcels, never()).save(any(ShoppingParcelEntity.class));
    }

    // ── D9 : photos de réception gardées ────────────────────────────────────

    @Test
    @DisplayName("D9 : un doublon de clé ne fait jamais tomber une photo de l'envoi courant (8 gardées, l'envoi en dernier)")
    void currentReceptionPhotosAreAlwaysKept() {
        List<String> merged = ShoppingService.mergedPhotoKeys("a,b,c,d,e,f,g,h", List.of("a", "x"));

        assertThat(merged).hasSize(ShoppingService.MAX_STORED_PHOTO_KEYS).contains("a", "x")
                .containsExactly("c", "d", "e", "f", "g", "h", "a", "x");
        assertThat(ShoppingService.mergedPhotoKeys("a,b", List.of("b", "c"))).containsExactly("a", "b", "c");
        assertThat(ShoppingService.mergedPhotoKeys(null, List.of("a"))).containsExactly("a");
        assertThat(ShoppingService.mergedPhotoKeys(" a , ,b", List.of())).containsExactly("a", "b");
        assertThat(ShoppingService.mergedPhotoKeys("a,b,c,d,e,f,g,h", List.of("e", "f", "g", "h")))
                .containsExactly("a", "b", "c", "d", "e", "f", "g", "h");
    }
}
