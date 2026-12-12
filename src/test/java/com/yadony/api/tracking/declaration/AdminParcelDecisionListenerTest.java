package com.yadony.api.tracking.declaration;

import com.yadony.api.admin.events.AdminParcelDecisionEvent;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminParcelDecisionListenerTest {

    private static final UUID DISPUTE_ID = UUID.randomUUID();
    private static final UUID ADMIN_ID = UUID.randomUUID();
    private static final UUID TRAVELER_ID = UUID.randomUUID();

    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock ParcelTransitions parcelTransitions;
    @Mock HandoverDeclarationService declarations;

    private AdminParcelDecisionListener listener;
    private BidEntity bid;
    private AnnouncementEntity announcement;

    @BeforeEach
    void setUp() {
        listener = new AdminParcelDecisionListener(bidRepository, announcementRepository, parcelTransitions,
                declarations);
        announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", UUID.randomUUID());
        announcement.setTravelerId(TRAVELER_ID);
        announcement.setTimezone("Europe/Paris");
        departs(LocalDate.now().minusDays(2));
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setAnnouncementId(announcement.getId());
        bid.setSenderId(UUID.randomUUID());
    }

    @Test
    void handedOver_acceptedBid_marksHandedOverAsAdmin_thenConfirmsHandoverDeclarations() {
        withBid(BidStatus.ACCEPTED);

        listener.onDecision(event(AdminParcelDecisionEvent.HANDED_OVER));

        InOrder order = inOrder(bidRepository, parcelTransitions, declarations);
        order.verify(bidRepository).lockForUpdate(bid.getId());
        order.verify(bidRepository).findById(bid.getId());
        order.verify(parcelTransitions).assertHandoverNotBlocked(bid);
        ArgumentCaptor<ParcelTransitions.HandoverInput> input =
                ArgumentCaptor.forClass(ParcelTransitions.HandoverInput.class);
        order.verify(parcelTransitions).markHandedOver(input.capture());
        order.verify(declarations).closeByAdminDecision(bid.getId(), DeclarationStage.HANDOVER,
                DeclarationStatus.CONFIRMED, ADMIN_ID);
        assertThat(input.getValue().bid()).isSameAs(bid);
        assertThat(input.getValue().announcement()).isSameAs(announcement);
        assertThat(input.getValue().travelerId()).isEqualTo(TRAVELER_ID);
        assertThat(input.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(input.getValue().auditSource()).isEqualTo("ADMIN");
        assertThat(input.getValue().photoKey()).isNull();
    }

    /**
     * Un achat en ligne ne passe {@code HANDED_OVER} que par la réception du voyageur (photos, poids, conformité) : la
     * décision de l'admin « remis » est ignorée, avec un WARN portant l'identifiant du colis, et rien ne change.
     */
    @Test
    void handedOver_shoppingParcel_isSkippedWithAWarning_noHandoverWithoutReception() {
        withBid(BidStatus.ACCEPTED);
        bid.setParcelKind(com.yadony.api.matching.ParcelKind.SHOPPING);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(AdminParcelDecisionListener.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
                new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            listener.onDecision(event(AdminParcelDecisionEvent.HANDED_OVER));
        } finally {
            logger.detachAppender(logs);
        }

        verifyNoInteractions(parcelTransitions, declarations);
        assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        assertThat(logs.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage()).contains(bid.getId().toString()));
    }

    @Test
    void handedOver_onBidAlreadyHandedOver_isIncompatible_nothingChanged() {
        withBid(BidStatus.HANDED_OVER);

        assertIncompatible(AdminParcelDecisionEvent.HANDED_OVER);
        verifyNoInteractions(parcelTransitions, declarations);
    }

    @Test
    void handedOver_blockedHandover_propagates_nothingChanged() {
        withBid(BidStatus.ACCEPTED);
        doThrow(YadonyBusinessException.localized(HttpStatus.CONFLICT, "handover-supplement-pending",
                "problem.handover-blocked.pending-request"))
                .when(parcelTransitions).assertHandoverNotBlocked(bid);

        assertThatThrownBy(() -> listener.onDecision(event(AdminParcelDecisionEvent.HANDED_OVER)))
                .isInstanceOf(YadonyBusinessException.class);
        verify(parcelTransitions, never()).markHandedOver(any());
        verifyNoInteractions(declarations);
    }

    @Test
    void delivered_enRouteBid_tripDeparted_marksDeliveredByAdmin_thenConfirmsDeliveryDeclarations() {
        withBid(BidStatus.IN_TRANSIT);

        listener.onDecision(event(AdminParcelDecisionEvent.DELIVERED));

        ArgumentCaptor<ParcelTransitions.DeliveryInput> input =
                ArgumentCaptor.forClass(ParcelTransitions.DeliveryInput.class);
        InOrder order = inOrder(bidRepository, parcelTransitions, declarations);
        order.verify(bidRepository).lockForUpdate(bid.getId());
        order.verify(parcelTransitions).markDelivered(input.capture());
        order.verify(declarations).closeByAdminDecision(bid.getId(), DeclarationStage.DELIVERY,
                DeclarationStatus.CONFIRMED, ADMIN_ID);
        assertThat(input.getValue().bid()).isSameAs(bid);
        assertThat(input.getValue().travelerId()).isEqualTo(TRAVELER_ID);
        assertThat(input.getValue().actorId()).isEqualTo(ADMIN_ID);
        assertThat(input.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(input.getValue().auditAction()).isEqualTo("DELIVERY_CONFIRMED_BY_ADMIN");
    }

    @Test
    void delivered_onAcceptedBid_isIncompatible() {
        withBid(BidStatus.ACCEPTED);

        assertIncompatible(AdminParcelDecisionEvent.DELIVERED);
        verifyNoInteractions(parcelTransitions, declarations);
    }

    @Test
    void delivered_onCompletedBid_isIncompatible() {
        withBid(BidStatus.COMPLETED);

        assertIncompatible(AdminParcelDecisionEvent.DELIVERED);
        verifyNoInteractions(parcelTransitions, declarations);
    }

    @Test
    void delivered_tripNotDeparted_isRefused_noPayout() {
        withBid(BidStatus.HANDED_OVER);
        departs(LocalDate.now().plusDays(3));

        assertThatThrownBy(() -> listener.onDecision(event(AdminParcelDecisionEvent.DELIVERED)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo(ParcelTransitions.TRIP_NOT_DEPARTED);
                });
        verify(parcelTransitions, never()).markDelivered(any());
        verifyNoInteractions(declarations);
    }

    @Test
    void notHandedOver_acceptedBid_closesHandoverDeclarations_withoutTransition() {
        withBid(BidStatus.ACCEPTED);

        listener.onDecision(event(AdminParcelDecisionEvent.NOT_HANDED_OVER));

        verify(declarations).closeByAdminDecision(bid.getId(), DeclarationStage.HANDOVER,
                DeclarationStatus.SUPERSEDED, ADMIN_ID);
        verifyNoInteractions(parcelTransitions);
    }

    @Test
    void notHandedOver_onBidInTransit_isIncompatible() {
        withBid(BidStatus.IN_TRANSIT);

        assertIncompatible(AdminParcelDecisionEvent.NOT_HANDED_OVER);
        verifyNoInteractions(parcelTransitions, declarations);
    }

    @Test
    void unknownDecision_isIncompatible() {
        withBid(BidStatus.ACCEPTED);

        assertIncompatible("LOST");
        verifyNoInteractions(parcelTransitions, declarations);
    }

    @Test
    void missingBid_is404() {
        when(bidRepository.findById(bid.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> listener.onDecision(event(AdminParcelDecisionEvent.HANDED_OVER)))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private void assertIncompatible(String decision) {
        assertThatThrownBy(() -> listener.onDecision(event(decision)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo(AdminParcelDecisionListener.INCOMPATIBLE);
                });
    }

    private void withBid(BidStatus status) {
        bid.setStatus(status);
        when(bidRepository.findById(bid.getId())).thenReturn(Optional.of(bid));
        org.mockito.Mockito.lenient().when(announcementRepository.findById(announcement.getId()))
                .thenReturn(Optional.of(announcement));
    }

    private void departs(LocalDate date) {
        announcement.setDepartureDate(date);
        announcement.setDepartureTime(LocalTime.of(10, 0));
    }

    private AdminParcelDecisionEvent event(String decision) {
        return new AdminParcelDecisionEvent(DISPUTE_ID, bid.getId(), decision, ADMIN_ID);
    }
}
