package com.yadony.api.cancellation;

import com.yadony.api.cancellation.events.CancellationConfirmedEvent;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.payments.cash.CommissionProperties;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CancellationNoShowTest {

    @Mock private CancellationRepository cancellationRepository;
    @Mock private RematchSuggestionRepository rematchSuggestionRepository;
    @Mock private BidRepository bidRepository;
    @Mock private AnnouncementRepository announcementRepository;
    @Mock private com.yadony.api.auth.UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private RematchService rematchService;
    @Mock private com.yadony.api.common.StorageService storageService;
    @Mock private DeliveryNoShowProcedureService deliveryNoShowProcedure;

    private CancellationService service;

    private static final UUID TRAVELER_ID = UUID.randomUUID();
    private static final UUID BID_ID      = UUID.randomUUID();
    private static final UUID SENDER_ID   = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        CommissionProperties commissionProps = new CommissionProperties(
                new BigDecimal("0.12"), new BigDecimal("1.00"), 24);
        service = new CancellationService(
                cancellationRepository, rematchSuggestionRepository,
                bidRepository, announcementRepository,
                userRepository, auditService, eventPublisher, commissionProps, rematchService, storageService, deliveryNoShowProcedure,
                org.mockito.Mockito.mock(com.yadony.api.requests.repository.NegotiationThreadRepository.class),
                org.mockito.Mockito.mock(com.yadony.api.cancellation.fee.SenderCancellationFeeRecorder.class));
    }

    private static final UUID ANNOUNCEMENT_ID = UUID.randomUUID();

    private BidEntity cashBid(BidStatus status, LocalDateTime handoverEnd) {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", BID_ID);
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setStatus(status);
        bid.setHandoverDeadline(handoverEnd);
        bid.setSenderId(SENDER_ID);
        bid.setAnnouncementId(ANNOUNCEMENT_ID);
        return bid;
    }

    private AnnouncementEntity announcementWithTraveler(UUID travelerId) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", ANNOUNCEMENT_ID);
        a.setTravelerId(travelerId);
        return a;
    }

    // ═══════════════════════════════ reportSenderNoShow ═══════════════════════

    @Nested
    class ReportSenderNoShow {

        @BeforeEach
        void annonceDuVoyageur() {
            lenient().when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcementWithTraveler(TRAVELER_ID)));
        }

        @Test
        void verrouilleLeColisAvantDeLireSonStatut() {
            // Course avec le scan de remise : sans le verrou, la déclaration lisait ACCEPTED
            // pendant que le scan (qui tient le verrou) passait le colis HANDED_OVER, et une
            // déclaration ouverte restait sur un colis parti.
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.reportSenderNoShow(BID_ID, TRAVELER_ID);

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository);
            order.verify(bidRepository).lockForUpdate(BID_ID);
            order.verify(bidRepository).findById(BID_ID);
        }

        @Test
        void refuseUnCompteQuiNEstPasLeVoyageurDuBid() {
            // Régression : le rôle TRAVELER est attribué à tout compte, il ne prouvait pas la
            // participation au bid. N'importe qui pouvait déclarer l'expéditeur d'un autre absent.
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            UUID intrus = UUID.randomUUID();

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, intrus))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            verify(cancellationRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
            verify(auditService, never()).log(any(), any(), any(), any(), any());
        }

        @Test
        void bidIntrouvable_404() {
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, TRAVELER_ID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }

        @Test
        void annonceIntrouvable_404() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, TRAVELER_ID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("announcement-not-found");
            verify(cancellationRepository, never()).save(any());
        }

        @Test
        void journaliseLaDeclarationDansLAudit() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.existsByBidIdAndNoShowStatusIn(any(), any())).thenReturn(false);
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.reportSenderNoShow(BID_ID, TRAVELER_ID);

            verify(auditService).log(org.mockito.ArgumentMatchers.eq("BID"),
                    org.mockito.ArgumentMatchers.eq(BID_ID),
                    org.mockito.ArgumentMatchers.eq("SENDER_NO_SHOW_REPORTED"),
                    org.mockito.ArgumentMatchers.eq(TRAVELER_ID), any());
        }

        @Test
        void allowsStripeBid() {
            // Produit : le signalement « expéditeur absent » couvre désormais cash ET Stripe.
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            bid.setPaymentMethod(PaymentMethod.STRIPE);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.existsByBidIdAndNoShowStatusIn(any(), any())).thenReturn(false);
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.reportSenderNoShow(BID_ID, TRAVELER_ID);

            ArgumentCaptor<CancellationEntity> captor = ArgumentCaptor.forClass(CancellationEntity.class);
            verify(cancellationRepository).save(captor.capture());
            assertThat(captor.getValue().getNoShowStatus())
                    .isEqualTo(CancellationStatus.PENDING_CONFIRMATION);
        }

        @Test
        void previentLExpediteurApresCommit() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.existsByBidIdAndNoShowStatusIn(any(), any())).thenReturn(false);
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.reportSenderNoShow(BID_ID, TRAVELER_ID);

            ArgumentCaptor<com.yadony.api.cancellation.events.SenderNoShowReportedEvent> captor =
                    ArgumentCaptor.forClass(com.yadony.api.cancellation.events.SenderNoShowReportedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().bidId()).isEqualTo(BID_ID);
            assertThat(captor.getValue().senderId()).isEqualTo(SENDER_ID);
            assertThat(captor.getValue().travelerId()).isEqualTo(TRAVELER_ID);
            assertThat(captor.getValue().contestationHours()).isEqualTo(24);
        }

        @Test
        void declarationDejaTranchee_409PlutotQuUneViolationDUnicite() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.existsByBidIdAndNoShowStatusIn(any(), any())).thenReturn(false);
            CancellationEntity rejected = new CancellationEntity();
            rejected.setNoShowStatus(CancellationStatus.RESOLVED);
            rejected.setAdminDecision(NoShowAdminDecision.REJECTED);
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(rejected));

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, TRAVELER_ID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo("noshow-already-reported");
                    });
            verify(cancellationRepository, never()).save(any());
        }

        @Test
        void failsWhenBidNotAccepted() {
            BidEntity bid = cashBid(BidStatus.PENDING, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, TRAVELER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(e.getErrorCode()).isEqualTo("bid-not-accepted");
                    });
        }

        @Test
        void failsBeforeHandoverDeadline() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(6));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, TRAVELER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(e.getErrorCode()).isEqualTo("noshow-too-early");
                    });
        }

        @Test
        void failsWhenCancellationAlreadyPending() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.existsByBidIdAndNoShowStatusIn(BID_ID,
                    List.of(CancellationStatus.PENDING_CONFIRMATION, CancellationStatus.CONFIRMED)))
                    .thenReturn(true);

            assertThatThrownBy(() -> service.reportSenderNoShow(BID_ID, TRAVELER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getErrorCode()).isEqualTo("noshow-already-reported");
                    });
        }

        @Test
        void createsPendingCancellationWithContestationDeadline() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(cancellationRepository.existsByBidIdAndNoShowStatusIn(any(), any())).thenReturn(false);
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.reportSenderNoShow(BID_ID, TRAVELER_ID);

            ArgumentCaptor<CancellationEntity> captor = ArgumentCaptor.forClass(CancellationEntity.class);
            verify(cancellationRepository).save(captor.capture());
            CancellationEntity saved = captor.getValue();
            assertThat(saved.getNoShowStatus()).isEqualTo(CancellationStatus.PENDING_CONFIRMATION);
            assertThat(saved.getReason()).isEqualTo(CancellationReason.SENDER_NO_SHOW.name());
            assertThat(saved.getContestationDeadline()).isNotNull();
            assertThat(saved.getContestationDeadline()).isAfterOrEqualTo(
                    java.time.OffsetDateTime.now().plusHours(23));
        }
    }

    // ═══════════════════════════════ confirmSenderNoShow ══════════════════════

    @Nested
    class ConfirmSenderNoShow {

        /** Seule la variante expéditeur existe : le colis de l'expéditeur, accepté, sauf mention contraire. */
        @BeforeEach
        void colisDeLExpediteur() {
            lenient().when(bidRepository.findById(BID_ID)).thenReturn(
                    Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
        }

        @Test
        void confirmsAndPublishesCancellationConfirmedEvent() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            c.setContestationDeadline(java.time.OffsetDateTime.now().plusHours(20));

            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.confirmSenderNoShow(BID_ID, SENDER_ID);

            assertThat(c.getNoShowStatus()).isEqualTo(CancellationStatus.CONFIRMED);

            ArgumentCaptor<CancellationConfirmedEvent> captor =
                    ArgumentCaptor.forClass(CancellationConfirmedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().bidId()).isEqualTo(BID_ID);
            assertThat(captor.getValue().reason()).isEqualTo(CancellationReason.SENDER_NO_SHOW);
        }

        @Test
        void colisDejaRemis_declarationClose_sansEvenementNiRemboursement() {
            // Ancienne donnée ou course passée : le colis voyage, l'absence n'a plus de sens.
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(bidRepository.findById(BID_ID)).thenReturn(
                    Optional.of(cashBid(BidStatus.IN_TRANSIT, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.confirmSenderNoShow(BID_ID, SENDER_ID);

            assertThat(c.getNoShowStatus()).isEqualTo(CancellationStatus.RESOLVED);
            verify(cancellationRepository).save(c);
            verify(eventPublisher, never()).publishEvent(any());
            verify(auditService).log(org.mockito.ArgumentMatchers.eq("CANCELLATION"), org.mockito.ArgumentMatchers.eq(c.getId()),
                    org.mockito.ArgumentMatchers.eq("SENDER_NO_SHOW_CLOSED_PARCEL_HANDED_OVER"), any(), any());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = CancellationStatus.class,
                names = {"RESOLVED", "CONFIRMED", "CONTESTED"})
        void declarationDejaLeveeOuTranchee_409_sansRienChanger(CancellationStatus decided) {
            // L'app affichait « absence confirmée » sur un 200 sans effet (déclaration levée par le scan).
            CancellationEntity c = new CancellationEntity();
            c.setBidId(BID_ID);
            c.setNoShowStatus(decided);
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));

            assertThatThrownBy(() -> service.confirmSenderNoShow(BID_ID, SENDER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getErrorCode()).isEqualTo("noshow-already-decided");
                    });
            assertThat(c.getNoShowStatus()).isEqualTo(decided);
            verify(cancellationRepository, never()).save(any());
            verifyNoInteractions(eventPublisher, auditService);
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository, cancellationRepository);
            order.verify(bidRepository).lockForUpdate(BID_ID);
            order.verify(cancellationRepository).findByBidId(BID_ID);
        }

        @Test
        void throws404WhenNoCancellation_notNoSuchElement() {
            // Régression : un bid sans annulation en attente levait
            // NoSuchElementException (orElseThrow sans argument) → 500. Doit
            // désormais être une YadonyBusinessException 404 (détecté par le load
            // test all-endpoints).
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.confirmSenderNoShow(BID_ID, SENDER_ID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        // La confirmation admin (ancien confirm-noshow) vit désormais dans
        // NoShowArbitrationService : voir NoShowArbitrationServiceTest.AncienPointDEntree.

        @Test
        void selfConfirm_doesNotWriteAdminAudit() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.confirmSenderNoShow(BID_ID, SENDER_ID);

            verify(auditService, never()).log(any(), any(), org.mockito.ArgumentMatchers.eq("NOSHOW_CONFIRMED_BY_ADMIN"), any(), any());
        }

        @Test
        void senderOverload_ownerConfirms() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);

            when(bidRepository.findById(BID_ID)).thenReturn(
                    Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.confirmSenderNoShow(BID_ID, SENDER_ID);

            assertThat(c.getNoShowStatus()).isEqualTo(CancellationStatus.CONFIRMED);
            verify(eventPublisher).publishEvent(any(CancellationConfirmedEvent.class));
        }

        @Test
        void senderOverload_colisDejaRemis_clotureAuditeeAuNomDeLExpediteur() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            when(bidRepository.findById(BID_ID)).thenReturn(
                    Optional.of(cashBid(BidStatus.HANDED_OVER, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));

            service.confirmSenderNoShow(BID_ID, SENDER_ID);

            assertThat(c.getNoShowStatus()).isEqualTo(CancellationStatus.RESOLVED);
            verify(eventPublisher, never()).publishEvent(any());
            verify(auditService).log("CANCELLATION", c.getId(), "SENDER_NO_SHOW_CLOSED_PARCEL_HANDED_OVER", SENDER_ID,
                    java.util.Map.of("bidId", BID_ID.toString(), "bidStatus", "HANDED_OVER",
                            "previousStatus", "PENDING_CONFIRMATION"));
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository);
            order.verify(bidRepository).lockForUpdate(BID_ID);
            order.verify(bidRepository, atLeastOnce()).findById(BID_ID);
        }

        @Test
        void senderOverload_nonOwnerForbidden() {
            when(bidRepository.findById(BID_ID)).thenReturn(
                    Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));

            assertThatThrownBy(() -> service.confirmSenderNoShow(BID_ID, UUID.randomUUID()))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .hasMessageContaining("expéditeur");
        }
    }

    // ═══════════════════════════════ contestSenderNoShow ══════════════════════

    @Nested
    class ContestSenderNoShow {

        @Test
        void publishesDisputeOpenedEvent() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            c.setContestationDeadline(java.time.OffsetDateTime.now().plusHours(10));

            when(bidRepository.findById(BID_ID))
                    .thenReturn(Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcementWithTraveler(TRAVELER_ID)));

            service.contestSenderNoShow(BID_ID, SENDER_ID);

            ArgumentCaptor<DisputeOpenedEvent> captor =
                    ArgumentCaptor.forClass(DisputeOpenedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            DisputeOpenedEvent event = captor.getValue();
            assertThat(event.getBidId()).isEqualTo(BID_ID);
            assertThat(event.getSenderId()).isEqualTo(SENDER_ID);
            assertThat(event.getTravelerId()).isEqualTo(TRAVELER_ID);
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = CancellationStatus.class,
                names = {"RESOLVED", "CONFIRMED", "CONTESTED"})
        void declarationDejaTranchee_409_rienNeChange(CancellationStatus decided) {
            // RESOLVED : levée par le scan de remise (colis parti) ou rejetée ; la contester la rouvrait.
            when(bidRepository.findById(BID_ID))
                    .thenReturn(Optional.of(cashBid(BidStatus.HANDED_OVER, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            CancellationEntity c = new CancellationEntity();
            c.setBidId(BID_ID);
            c.setNoShowStatus(decided);
            c.setContestationDeadline(java.time.OffsetDateTime.now().plusHours(10));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));

            assertThatThrownBy(() -> service.contestSenderNoShow(BID_ID, SENDER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getErrorCode()).isEqualTo("noshow-already-decided");
                    });
            assertThat(c.getNoShowStatus()).isEqualTo(decided);
            verify(cancellationRepository, never()).save(any());
            verifyNoInteractions(eventPublisher);
        }

        @Test
        void verrouilleLeColisAvantDeLireLaDeclaration() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            c.setContestationDeadline(java.time.OffsetDateTime.now().plusHours(10));
            when(bidRepository.findById(BID_ID))
                    .thenReturn(Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcementWithTraveler(TRAVELER_ID)));

            service.contestSenderNoShow(BID_ID, SENDER_ID);

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository, cancellationRepository);
            order.verify(bidRepository).lockForUpdate(BID_ID);
            order.verify(bidRepository).findById(BID_ID);
            order.verify(cancellationRepository).findByBidId(BID_ID);
            assertThat(c.getNoShowStatus()).isEqualTo(CancellationStatus.CONTESTED);
        }

        @Test
        void sansDeclaration_404() {
            when(bidRepository.findById(BID_ID))
                    .thenReturn(Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.contestSenderNoShow(BID_ID, SENDER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        void failsAfterDeadline() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            CancellationEntity c = new CancellationEntity();
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            c.setContestationDeadline(java.time.OffsetDateTime.now().minusHours(1));

            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));

            assertThatThrownBy(() -> service.contestSenderNoShow(BID_ID, SENDER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(e.getErrorCode()).isEqualTo("noshow-contestation-closed");
                    });
        }

        @Test
        void failsIfDeadlineIsNull() {
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            CancellationEntity c = new CancellationEntity();
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            c.setContestationDeadline(null);

            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));

            assertThatThrownBy(() -> service.contestSenderNoShow(BID_ID, SENDER_ID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(e.getErrorCode()).isEqualTo("noshow-contestation-closed");
                    });
        }

        @Test
        void failsWhenCallerIsNotSender() {
            UUID otherUserId = UUID.randomUUID();
            BidEntity bid = cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
            // SENDER_ID is set in cashBid(); otherUserId != SENDER_ID
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            assertThatThrownBy(() -> service.contestSenderNoShow(BID_ID, otherUserId))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                    .hasMessageContaining("expéditeur");
        }

        @Test
        void marksAsContestedBeforeDeadline() {
            CancellationEntity c = new CancellationEntity();
            ReflectionTestUtils.setField(c, "id", UUID.randomUUID());
            c.setBidId(BID_ID);
            c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            c.setContestationDeadline(java.time.OffsetDateTime.now().plusHours(10));

            when(bidRepository.findById(BID_ID))
                    .thenReturn(Optional.of(cashBid(BidStatus.ACCEPTED, LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))));
            when(cancellationRepository.findByBidId(BID_ID)).thenReturn(Optional.of(c));
            when(cancellationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(announcementWithTraveler(TRAVELER_ID)));

            service.contestSenderNoShow(BID_ID, SENDER_ID);

            assertThat(c.getNoShowStatus()).isEqualTo(CancellationStatus.CONTESTED);
        }
    }
}
