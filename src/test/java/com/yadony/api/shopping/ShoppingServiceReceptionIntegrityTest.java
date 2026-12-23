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
import com.yadony.api.shopping.dto.ReceptionRequest;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.TrackingEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Seule l'unicité de l'étape DEPART (V48) devient « déjà reçu » (409) à la remise ; toute autre violation d'intégrité
 * (longueur de colonne, clé étrangère...) est relancée telle quelle, jamais déguisée en 409.
 */
@DisplayName("Réception d'un colis achat en ligne : violations d'intégrité à la remise")
class ShoppingServiceReceptionIntegrityTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ParcelTransitions transitions = mock(ParcelTransitions.class);
    private final TrackingEventRepository trackingEvents = mock(TrackingEventRepository.class);
    private final ShoppingService service = new ShoppingService(parcels,
            mock(ShoppingOrderRepository.class), bids, announcements, users, mock(PickupAddressRepository.class),
            mock(AuditService.class), events, transitions, trackingEvents);

    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private ReceptionRequest request;

    @BeforeEach
    void setUp() {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(UUID.randomUUID());
        bid.setSenderId(UUID.randomUUID());
        bid.setStatus(BidStatus.ACCEPTED);
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTravelerId(travelerId);
        trip.setStatus(AnnouncementStatus.ACTIVE);
        trip.setDepartureDate(LocalDate.now().plusDays(10));
        ShoppingParcelEntity parcel = new ShoppingParcelEntity(bidId, "Zara", LocalDate.now().plusDays(3));
        parcel.setState(ShoppingParcelState.CONSENTED);

        when(users.findIdByFirebaseUid("uid")).thenReturn(Optional.of(travelerId));
        when(bids.findByIdForUpdate(bidId)).thenReturn(Optional.of(bid));
        when(announcements.findById(bid.getAnnouncementId())).thenReturn(Optional.of(trip));
        when(parcels.findByBidId(bidId)).thenReturn(Optional.of(parcel));
        request = new ReceptionRequest(List.of("tracking/" + bidId + "/1.jpg"), new BigDecimal("2.5"), true, null, null, null);
    }

    @Test
    @DisplayName("unicité de l'étape DEPART violée : 409 shopping-already-received")
    void duplicateDepartConstraintIs409() {
        doThrow(new DataIntegrityViolationException("could not execute statement",
                new RuntimeException("ERROR: duplicate key value violates unique constraint "
                        + "\"uq_tracking_one_depart_per_bid\"")))
                .when(transitions).markHandedOver(any());

        assertThatThrownBy(() -> service.confirmReception(bidId, "uid", request))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("shopping-already-received");
                });
    }

    @Test
    @DisplayName("D6 : photo d'un autre colis : 422 invalid-photo-url, message sans jargon (ni « S3 » ni « bid ») en FR et EN")
    void foreignPhotoKeyMessageHasNoJargon() {
        ReceptionRequest foreign = new ReceptionRequest(List.of("tracking/" + UUID.randomUUID() + "/1.jpg"),
                new BigDecimal("2.5"), true, null, null, null);
        com.yadony.api.common.i18n.Messages en = new com.yadony.api.common.i18n.Messages(
                com.yadony.api.common.i18n.MessageSourceFactory.create(), com.yadony.api.common.i18n.AppLanguage.EN);

        assertThatThrownBy(() -> service.confirmReception(bidId, "uid", foreign))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("invalid-photo-url");
                    assertThat(e.getMessage()).doesNotContain("S3").doesNotContainIgnoringCase("bid");
                    assertThat(e.getDetail(en)).doesNotContain("S3").doesNotContainIgnoringCase("bid");
                });
    }

    @Test
    @DisplayName("autre violation d'intégrité (valeur trop longue) : relancée telle quelle, jamais un faux 409")
    void otherIntegrityViolationIsRethrown() {
        DataIntegrityViolationException tooLong = new DataIntegrityViolationException("could not execute statement",
                new RuntimeException("ERROR: value too long for type character varying(1024)"));
        doThrow(tooLong).when(transitions).markHandedOver(any());

        assertThatThrownBy(() -> service.confirmReception(bidId, "uid", request)).isSameAs(tooLong);
        verify(events, never()).publishEvent(any(Object.class));
    }
}
