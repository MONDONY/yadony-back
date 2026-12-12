package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Fin d'un colis achat en ligne : fiche close, carton signalé une seule fois si l'achat reçu reste chez le voyageur. */
@DisplayName("ShoppingParcelClosure : fiche close et carton orphelin")
class ShoppingParcelClosureTest {

    private final BidRepository bids = mock(BidRepository.class);
    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ShoppingParcelClosure closure =
            new ShoppingParcelClosure(bids, parcels, announcements, audit, events);

    private final UUID travelerId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private BidEntity bid;
    private ShoppingParcelEntity parcel;

    @BeforeEach
    void setUp() {
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setAnnouncementId(UUID.randomUUID());
        bid.setSenderId(senderId);
        bid.setParcelKind(ParcelKind.SHOPPING);
        bid.setStatus(BidStatus.CANCELLED);
        when(bids.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        parcel = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.of(2026, 12, 20));
        parcel.setState(ShoppingParcelState.RECEIVED_DEFERRED);
        parcel.setReceptionStreet("12 rue des Lilas");
        parcel.setReceptionRecipientName("Fatou Sylla");
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(parcel));

        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTravelerId(travelerId);
        when(announcements.findById(bid.getAnnouncementId())).thenReturn(Optional.of(trip));
    }

    private void received() {
        parcel.setReceivedAt(LocalDateTime.now().minusDays(1));
        parcel.setReceivedConform(true);
    }

    @Test
    @DisplayName("annulé après la réception : carton signalé, audit sans donnée personnelle, événement, fiche close")
    void cancelledAfterReceptionFlagsTheStrayCartonAndCloses() {
        received();

        closure.closeIfEnded(bid.getId());

        assertThat(parcel.getStrayArrivalAt()).isNotNull();
        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.CLOSED);
        assertThat(parcel.getReceivedAt()).as("la réception reste").isNotNull();
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(audit).log(eq("BID"), eq(bid.getId()), eq("SHOPPING_STRAY_FLAGGED"), isNull(), payload.capture());
        assertThat(payload.getValue()).containsEntry("bidStatus", "CANCELLED")
                .containsEntry("cause", ShoppingParcelClosure.CAUSE_BID_CLOSED);
        assertThat(payload.getValue().toString()).doesNotContain("Lilas").doesNotContain("Sylla");
        verify(events).publishEvent(new ShoppingStrayArrivalEvent(bid.getId(), senderId, travelerId));
    }

    @Test
    @DisplayName("refusé après la réception : même signalement")
    void refusedAfterReceptionFlagsTheStrayCarton() {
        received();
        bid.setStatus(BidStatus.PARCEL_REFUSED);

        closure.closeIfEnded(bid.getId());

        assertThat(parcel.getStrayArrivalAt()).isNotNull();
        verify(events).publishEvent(any(ShoppingStrayArrivalEvent.class));
    }

    @Test
    @DisplayName("carton déjà signalé (voyageur ou échéance) : aucune seconde alerte, la fiche est seulement close")
    void alreadyFlaggedIsNotFlaggedTwice() {
        received();
        LocalDateTime flagged = LocalDateTime.now().minusHours(2);
        parcel.setStrayArrivalAt(flagged);

        closure.closeIfEnded(bid.getId());

        assertThat(parcel.getStrayArrivalAt()).isEqualTo(flagged);
        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.CLOSED);
        verifyNoInteractions(events, audit);
    }

    @Test
    @DisplayName("jamais reçu : rien à signaler, fiche close")
    void neverReceivedOnlyCloses() {
        closure.closeIfEnded(bid.getId());

        assertThat(parcel.getStrayArrivalAt()).isNull();
        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.CLOSED);
        verifyNoInteractions(events, audit);
    }

    @Test
    @DisplayName("livré : fiche close, aucun carton orphelin")
    void deliveredClosesWithoutStray() {
        received();
        parcel.setState(ShoppingParcelState.RECEIVED);
        bid.setStatus(BidStatus.COMPLETED);

        closure.closeIfEnded(bid.getId());

        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.CLOSED);
        assertThat(parcel.getStrayArrivalAt()).isNull();
        verifyNoInteractions(events, audit);
    }

    @Test
    @DisplayName("refusé avant acceptation, expiré : fiche close")
    void rejectedOrExpiredClose() {
        for (BidStatus status : new BidStatus[] {BidStatus.REJECTED, BidStatus.EXPIRED,
                BidStatus.NEGOTIATION_CLOSED}) {
            parcel.setState(ShoppingParcelState.CONSENTED);
            bid.setStatus(status);

            closure.closeIfEnded(bid.getId());

            assertThat(parcel.getState()).as(status.name()).isEqualTo(ShoppingParcelState.CLOSED);
        }
        verifyNoInteractions(events);
    }

    @Test
    @DisplayName("colis encore en cours, colis ordinaire, offre ou fiche absente : rien")
    void liveStandardOrMissingIsLeftAlone() {
        received();
        bid.setStatus(BidStatus.ACCEPTED);
        closure.closeIfEnded(bid.getId());
        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.RECEIVED_DEFERRED);

        bid.setStatus(BidStatus.CANCELLED);
        bid.setParcelKind(ParcelKind.STANDARD);
        closure.closeIfEnded(bid.getId());

        bid.setParcelKind(ParcelKind.SHOPPING);
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());
        closure.closeIfEnded(bid.getId());

        UUID unknown = UUID.randomUUID();
        when(bids.findByIdForUpdate(unknown)).thenReturn(Optional.empty());
        closure.closeIfEnded(unknown);

        assertThat(parcel.getState()).isEqualTo(ShoppingParcelState.RECEIVED_DEFERRED);
        assertThat(parcel.getStrayArrivalAt()).isNull();
        verify(parcels, never()).save(any());
        verifyNoInteractions(events, audit);
    }

    @Test
    @DisplayName("fiche déjà close et carton signalé : aucune écriture")
    void alreadyClosedWritesNothing() {
        received();
        parcel.setStrayArrivalAt(LocalDateTime.now());
        parcel.setState(ShoppingParcelState.CLOSED);

        closure.closeIfEnded(bid.getId());

        verify(parcels, never()).save(any());
        verify(audit, never()).log(anyString(), any(UUID.class), anyString(), any(), anyMap());
    }

    @Test
    @DisplayName("trajet introuvable : carton signalé quand même, voyageur inconnu dans l'événement")
    void missingTripStillFlags() {
        received();
        when(announcements.findById(bid.getAnnouncementId())).thenReturn(Optional.empty());

        closure.closeIfEnded(bid.getId());

        verify(events).publishEvent(new ShoppingStrayArrivalEvent(bid.getId(), senderId, null));
    }
}
