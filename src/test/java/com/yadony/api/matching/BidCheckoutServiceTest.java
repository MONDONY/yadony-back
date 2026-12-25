package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.Role;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.BidCheckoutRequest;
import com.yadony.api.matching.dto.BidCheckoutResponse;
import com.yadony.api.payments.PaymentService;
import com.yadony.api.payments.dto.CreatePaymentRequest;
import com.yadony.api.payments.dto.PaymentResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BidCheckoutServiceTest {

    @Mock private BidRepository bidRepository;
    @Mock private AnnouncementRepository announcementRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private PaymentService paymentService;
    @Mock private BidGridItemRepository bidGridItemRepository;
    @Mock private AnnouncementPriceGridItemRepository annGridItemRepository;
    @Mock private BidPhotoService bidPhotoService;
    @Mock private com.yadony.api.common.commission.CommissionGridService commissionGridService;
    @Mock private HttpServletRequest httpRequest;
    @Mock private org.springframework.context.ApplicationEventPublisher eventPublisher;

    @Spy private BidRecipientDesignation recipientDesignation = new BidRecipientDesignation(null, null);
    /** Vraie règle douane (seuil 500 €) : les trajets carte de ces tests sont en euros, aucun taux n'est lu. */
    @Spy private com.yadony.api.common.customs.CustomsValuePolicy customsValuePolicy =
        new com.yadony.api.common.customs.CustomsValuePolicy(new com.yadony.api.payments.currency.ExchangeRateService(
            mock(com.yadony.api.payments.currency.ExchangeRateLookup.class)));
    @Mock private com.yadony.api.promo.PromoService promoService;
    @InjectMocks private BidCheckoutService service;

    private UserEntity sender;
    private AnnouncementEntity announcement;
    private BidCheckoutRequest req;

    @BeforeEach
    void setUp() {
        sender = new UserEntity();
        ReflectionTestUtils.setField(sender, "id", UUID.randomUUID());
        sender.setFirebaseUid("uid-sender");
        sender.setRoles(new HashSet<>());

        announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", UUID.randomUUID());
        announcement.setTravelerId(UUID.randomUUID());
        announcement.setStatus(AnnouncementStatus.ACTIVE);
        announcement.setAvailableKg(new BigDecimal("10.00"));
        announcement.setTotalKg(new BigDecimal("10.00"));

        req = new BidCheckoutRequest(
            announcement.getId(),
            new BigDecimal("2.00"),
            "test", "OTHER",
            "Recipient", "+221771234567", true, null, null);

        lenient().when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        lenient().when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
        lenient().when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
    }

    private PaymentResponse stubPaymentResponse() {
        return new PaymentResponse(UUID.randomUUID(), UUID.randomUUID(), "secret_xyz",
                                   BigDecimal.TEN, BigDecimal.ONE, "PENDING", "pi_test123");
    }

    private PaymentResponse stubPaymentResponse(String currency) {
        return new PaymentResponse(UUID.randomUUID(), UUID.randomUUID(), "secret_xyz",
                                   BigDecimal.TEN, BigDecimal.ONE, "PENDING", "pi_test123", currency);
    }

    @Test
    void creates_bid_in_AWAITING_PAYMENT_and_delegates_to_payment_service() {
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.checkout("uid-sender", req, httpRequest);

        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
        assertThat(bid.getAwaitingPaymentExpiresAt()).isNotNull();
        assertThat(resp.clientSecret()).isEqualTo("secret_xyz");
    }

    @Test
    void checkout_publie_la_description_pour_la_detection_d_envoi_d_argent() {
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        ArgumentCaptor<com.yadony.api.matching.events.BidDescriptionSubmittedEvent> event =
            ArgumentCaptor.forClass(com.yadony.api.matching.events.BidDescriptionSubmittedEvent.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue().bidId()).isNotNull();
        assertThat(event.getValue().senderId()).isEqualTo(sender.getId());
        assertThat(event.getValue().description()).isEqualTo("test");
    }

    @Test
    void checkout_response_exposes_the_payment_currency_for_local_display() {
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse("usd"));

        BidCheckoutResponse response = service.checkout("uid-sender", req, httpRequest);

        assertThat(response.currency()).isEqualTo("usd");
    }

    // C2 : normalisation à l'écriture — un client pas à jour envoie un libellé/code
    // legacy, le bid doit être persisté avec le libellé canonique.
    @Test
    void checkout_legacyContentCategory_isNormalizedOnWrite() {
        BidCheckoutRequest legacyReq = new BidCheckoutRequest(
            announcement.getId(), new BigDecimal("2.00"),
            "test", "Hi-fi, Téléphone",
            "Recipient", "+221771234567", true, null, null);

        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", legacyReq, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getContentCategory())
            .isEqualTo("Téléphone & électronique");
    }

    @Test
    void rejects_inactive_announcement() {
        announcement.setStatus(AnnouncementStatus.CANCELLED);
        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void rejects_bidding_on_own_announcement() {
        announcement.setTravelerId(sender.getId());
        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void rejects_checkout_on_dedicated_trip_with_surplus_not_open() {
        // Dedicated trip (linked to a negotiation) whose surplus has NOT been opened:
        // a third-party sender must not be able to drive an escrow against the reserved
        // capacity. The trip is ACTIVE with availableKg == reserved weight, so only this
        // guard stops the checkout.
        announcement.setLinkedPackageRequestId(UUID.randomUUID());
        announcement.setSurplusPublished(false);

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> {
                YadonyBusinessException ex = (YadonyBusinessException) e;
                assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                assertThat(ex.getErrorCode()).isEqualTo("surplus-not-open");
            });
        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void allows_checkout_on_dedicated_trip_once_surplus_published() {
        // Surplus opened by the traveler + weight ≤ availableKg → the guard lets the
        // checkout proceed and an escrow is created.
        announcement.setLinkedPackageRequestId(UUID.randomUUID());
        announcement.setSurplusPublished(true);
        announcement.setReservedKg(new BigDecimal("5.00"));
        announcement.setAvailableKg(new BigDecimal("8.00")); // surplus = 8 kg, req weight = 2 kg

        when(bidRepository.save(any())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.checkout("uid-sender", req, httpRequest);

        assertThat(resp.clientSecret()).isEqualTo("secret_xyz");
        verify(paymentService).createEscrow(any(CreatePaymentRequest.class), eq("uid-sender"));
    }

    @Test
    void rejects_checkout_for_reserved_sender_on_own_dedicated_trip() {
        // The negotiating sender already holds the reserved capacity on this dedicated
        // trip. Even once the surplus is published, they must not be able to checkout a
        // second parcel on the same trip (would be two shipments for one sender).
        announcement.setLinkedPackageRequestId(UUID.randomUUID());
        announcement.setSurplusPublished(true);
        announcement.setReservedSenderId(sender.getId());      // this sender is the reserved one
        announcement.setReservedKg(new BigDecimal("5.00"));
        announcement.setAvailableKg(new BigDecimal("8.00"));   // surplus = 8 kg, req weight = 2 kg

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> {
                YadonyBusinessException ex = (YadonyBusinessException) e;
                assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                assertThat(ex.getErrorCode()).isEqualTo("reserved-sender-cannot-bid");
            });
        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void allows_weight_exceeding_capacity_and_reserves_nothing() {
        // La place ne se prend qu'à l'acceptation : une demande de 2 kg sur 1 kg restant est créée,
        // le voyageur augmentera la capacité (ou refusera) au moment d'accepter.
        announcement.setAvailableKg(new BigDecimal("1.00"));
        announcement.setTotalKg(new BigDecimal("1.00"));
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getWeightKg()).isEqualByComparingTo("2.00");
        assertThat(announcement.getAvailableKg()).isEqualByComparingTo("1.00");
    }

    @Test
    void allows_checkout_on_full_trip() {
        announcement.setStatus(AnnouncementStatus.FULL);
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
    }

    @Test
    void kgFree_allows_weight_above_stored_availableKg() {
        // KG_FREE : availableKg stocké = 1 (factice), poids demandé = 2 > 1.
        // Sans la garde KG_FREE, le checkout rejetterait à tort (422
        // weight-exceeds-capacity). Avec la garde, le bid est créé.
        announcement.setCapacityUnit(CapacityUnit.KG_FREE);
        announcement.setAvailableKg(new BigDecimal("1.00"));
        announcement.setTotalKg(new BigDecimal("1.00"));

        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.checkout("uid-sender", req, httpRequest);

        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
        assertThat(bid.getWeightKg()).isEqualByComparingTo("2.00");
        assertThat(resp.clientSecret()).isEqualTo("secret_xyz");
    }

    private BidCheckoutRequest checkoutRequest(String weightKg, String itemSize) {
        return new BidCheckoutRequest(announcement.getId(), new BigDecimal(weightKg),
            "test", "OTHER", "Recipient", "+221771234567", true, null, null, null, itemSize);
    }

    @Test
    void checkout_appliesSameRule_parcelTooHeavy() {
        announcement.setAvailableKg(new BigDecimal("100.00"));
        announcement.setTotalKg(new BigDecimal("100.00"));
        announcement.setMaxParcelWeightKg(new BigDecimal("20.00"));

        assertThatThrownBy(() -> service.checkout("uid-sender", checkoutRequest("25.00", null), httpRequest))
            .isInstanceOfSatisfying(YadonyBusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-heavy"));

        // Refus AVANT toute écriture et tout paiement : ni bid, ni escrow.
        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void checkout_appliesSameRule_parcelTooBig() {
        announcement.setMaxItemSize(ItemSize.M);

        assertThatThrownBy(() -> service.checkout("uid-sender", checkoutRequest("2.00", "L"), httpRequest))
            .isInstanceOfSatisfying(YadonyBusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-big"));

        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void checkout_withoutItemSize_onSizedTrip_acceptedAndBidHasNoSize() {
        announcement.setMaxItemSize(ItemSize.M);
        announcement.setMaxParcelWeightKg(new BigDecimal("20.00"));
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getItemSize()).isNull();
    }

    @Test
    void checkout_recordsItemSizeOnTheBid_andAcceptsTonnes() {
        announcement.setTransportMode(TransportMode.CAR);
        announcement.setMaxItemSize(ItemSize.XL);
        announcement.setAvailableKg(new BigDecimal("1500.00"));
        announcement.setTotalKg(new BigDecimal("1500.00"));
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", checkoutRequest("1200", "l"), httpRequest);

        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getWeightKg()).isEqualByComparingTo("1200");
        assertThat(bid.getItemSize()).isEqualTo(ItemSize.L);
    }

    @Test
    void rejects_existing_in_progress_bid() {
        when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                eq(sender.getId()), eq(announcement.getId()), any()))
            .thenReturn(true);
        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void auto_assigns_SENDER_role() {
        when(bidRepository.save(any())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(), anyString())).thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        assertThat(sender.getRoles()).contains(Role.SENDER);
        verify(userRepository).save(sender);
    }

    @Test
    void throws_when_user_not_found() {
        when(userRepository.findByFirebaseUid("unknown-uid")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.checkout("unknown-uid", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo("user-not-found"));
    }

    @Test
    void throws_when_announcement_not_found() {
        BidCheckoutRequest unknownAnn = new BidCheckoutRequest(
            UUID.randomUUID(), new BigDecimal("2"),
            "test", "OTHER", "Recipient", "+221771234567", true, null, null);
        when(announcementRepository.findByIdForUpdate(unknownAnn.announcementId())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.checkout("uid-sender", unknownAnn, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo("announcement-not-found"));
    }

    @Test
    void resumes_awaiting_payment_bid_idempotently() {
        BidEntity existing = new BidEntity();
        ReflectionTestUtils.setField(existing, "id", UUID.randomUUID());
        existing.setStatus(BidStatus.AWAITING_PAYMENT);
        existing.setAwaitingPaymentExpiresAt(java.time.LocalDateTime.now().plusMinutes(10));

        when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT))
            .thenReturn(Optional.of(existing));
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.checkout("uid-sender", req, httpRequest);

        assertThat(resp.bidId()).isEqualTo(existing.getId());
        assertThat(resp.clientSecret()).isEqualTo("secret_xyz");
        verify(bidRepository, never()).save(any());
    }

    // ── Code promo ───────────────────────────────────────────────────────────

    private BidCheckoutRequest withPromo(String code) {
        return new BidCheckoutRequest(announcement.getId(), new BigDecimal("2.00"), "test", "OTHER",
            "Recipient", "+221771234567", true, null, null, null, null, null, null, null, null,
            code, null, null, null);
    }

    private BidEntity awaitingBid(String promoCode) {
        BidEntity existing = new BidEntity();
        ReflectionTestUtils.setField(existing, "id", UUID.randomUUID());
        existing.setStatus(BidStatus.AWAITING_PAYMENT);
        existing.setPromoCode(promoCode);
        when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT)).thenReturn(Optional.of(existing));
        return existing;
    }

    @Test
    void checkout_withPromo_validatesItAndStoresItOnTheBid() {
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", withPromo(" welcome10 "), httpRequest);

        assertThat(savedBid.getAllValues().get(0).getPromoCode()).isEqualTo("WELCOME10");
        verify(promoService).validateAndGetDiscount("WELCOME10", sender.getId(),
            com.yadony.api.promo.PromoCodeTarget.SENDER);
    }

    @Test
    void checkout_withInvalidPromo_createsNothing() {
        when(promoService.validateAndGetDiscount(any(), any(), any())).thenThrow(
            new YadonyBusinessException(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, "promo-expired", "Code expiré", "expiré"));

        assertThatThrownBy(() -> service.checkout("uid-sender", withPromo("VIEUX"), httpRequest))
            .isInstanceOfSatisfying(YadonyBusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("promo-expired"));

        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), any());
    }

    @Test
    void resume_withAnotherPromo_repricesTheEscrow() {
        awaitingBid(null);
        when(paymentService.createEscrowWithNewPromo(any(), eq("uid-sender"), eq("WELCOME10")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", withPromo("WELCOME10"), httpRequest);

        verify(paymentService, never()).createEscrow(any(), any());
    }

    @Test
    void resume_withTheSamePromo_isNotRevalidated() {
        awaitingBid("WELCOME10");
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", withPromo("welcome10"), httpRequest);

        verify(paymentService, never()).createEscrowWithNewPromo(any(), any(), any());
        verify(promoService, never()).validateAndGetDiscount(any(), any(), any());
    }

    @Test
    void resume_ofANegotiatedPrice_ignoresThePromo() {
        awaitingBid(null).setNegotiatedGrossEur(new BigDecimal("40.00"));
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", withPromo("WELCOME10"), httpRequest);

        verify(paymentService, never()).createEscrowWithNewPromo(any(), any(), any());
    }

    @Test
    void hiddenAnnouncement_newCheckout_isRejected_with409_andNothingIsCreated() {
        announcement.setHidden(true);

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> {
                YadonyBusinessException ex = (YadonyBusinessException) e;
                assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                assertThat(ex.getErrorCode()).isEqualTo("announcement-hidden");
            });
        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void hiddenAnnouncement_existingAwaitingPaymentBid_isStillResumed() {
        announcement.setHidden(true);
        BidEntity existing = new BidEntity();
        ReflectionTestUtils.setField(existing, "id", UUID.randomUUID());
        existing.setStatus(BidStatus.AWAITING_PAYMENT);
        existing.setAwaitingPaymentExpiresAt(java.time.LocalDateTime.now().plusMinutes(10));
        when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT))
            .thenReturn(Optional.of(existing));
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.checkout("uid-sender", req, httpRequest);

        assertThat(resp.bidId()).isEqualTo(existing.getId());
    }

    /** Ordre global colis → annonce → paiement (PROD_CHECKLIST 9.25), le même que negotiationCheckout. */
    @Test
    void checkout_resume_locksTheBidBeforeTheAnnouncement_andReloadsItUnderLock() {
        BidEntity existing = new BidEntity();
        ReflectionTestUtils.setField(existing, "id", UUID.randomUUID());
        existing.setStatus(BidStatus.AWAITING_PAYMENT);
        existing.setAwaitingPaymentExpiresAt(java.time.LocalDateTime.now().plusMinutes(10));
        when(bidRepository.findIdBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT))
            .thenReturn(Optional.of(existing.getId()));
        when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT))
            .thenReturn(Optional.of(existing));
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository, announcementRepository);
        order.verify(bidRepository).lockForUpdate(existing.getId());
        order.verify(announcementRepository).findByIdForUpdate(announcement.getId());
        order.verify(bidRepository).findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT);
    }

    @Test
    void checkout_withoutBidToResume_takesNoBidLock() {
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        verify(bidRepository, never()).lockForUpdate(any());
    }

    /** La transaction PostgreSQL est déjà avortée : un conflit de verrou n'est jamais avalé. */
    @Test
    void negotiationCheckout_lockConflictDuringSelfHealing_isRethrown() {
        BidEntity bid = negotiatedBid();
        bid.setPaymentIntentId("pi_deadlock");
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        when(paymentService.confirmBidPaymentWithinCaller(bid.getId()))
                .thenThrow(new org.springframework.dao.CannotAcquireLockException("deadlock detected"));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(org.springframework.dao.PessimisticLockingFailureException.class);
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void resolveClientIp_uses_last_x_forwarded_for_value() {
        when(httpRequest.getHeader("X-Forwarded-For")).thenReturn("1.2.3.4, 5.6.7.8, 9.10.11.12");
        when(bidRepository.save(any())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(), anyString())).thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
        verify(bidRepository, atLeastOnce()).save(captor.capture());
        assertThat(captor.getAllValues().get(0).getDisclaimerSignedIp()).isEqualTo("9.10.11.12");
    }

    // ── negotiationCheckout : payer un accord de prix déjà conclu ────────────────
    //
    // POST /bids/checkout crée toujours un bid neuf. Un accord négocié porte sur un bid
    // qui EXISTE déjà (il a porté toute la discussion), et le repasser par checkout en
    // créerait un doublon tout en perdant le prix convenu. D'où ce second chemin, qui
    // n'ouvre l'escrow que sur le bid existant.

    private BidEntity negotiatedBid() {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        b.setAnnouncementId(announcement.getId());
        b.setSenderId(sender.getId());
        b.setStatus(BidStatus.AWAITING_PAYMENT);
        b.setNegotiatedGrossEur(new BigDecimal("45.00"));
        b.setNegotiatedNetEur(new BigDecimal("42.86"));
        b.setCommissionRate(new BigDecimal("0.05"));
        b.setAwaitingPaymentExpiresAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(24));
        return b;
    }

    @Test
    void negotiationCheckout_opensEscrowOnTheExistingBid_withoutCreatingANewOne() {
        BidEntity bid = negotiatedBid();
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        ArgumentCaptor<CreatePaymentRequest> payReq = ArgumentCaptor.forClass(CreatePaymentRequest.class);
        when(paymentService.createEscrow(payReq.capture(), eq("uid-sender")))
                .thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.negotiationCheckout("uid-sender", bid.getId());

        assertThat(payReq.getValue().getBidId()).isEqualTo(bid.getId());
        // Aucun montant client : le serveur relit l'accord figé sur le bid.
        assertThat(payReq.getValue().getTotalNetEur()).isNull();
        assertThat(resp.bidId()).isEqualTo(bid.getId());
        assertThat(resp.clientSecret()).isEqualTo("secret_xyz");
        assertThat(resp.expiresAt()).isEqualTo(bid.getAwaitingPaymentExpiresAt());
        // Le PaymentIntent est reporté sur le bid, sans quoi ni confirm-payment ni
        // AwaitingPaymentCleanupScheduler ne sauraient le retrouver.
        assertThat(bid.getPaymentIntentId()).isEqualTo("pi_test123");
    }

    // ── Auto-réparation d'un bid dont l'escrow est déjà actif ────────────────────
    //
    // Régression : quand NI le webhook Stripe NI POST /bids/{id}/confirm-payment
    // n'ont promu le bid, il reste AWAITING_PAYMENT alors que son paiement est bien
    // en ESCROW. L'expéditeur revoyait « à payer », et tout nouveau paiement se
    // heurtait au 409 payment-already-completed de createEscrow — sans issue, même
    // après annulation (la reprise d'idempotence de checkout() le ramenait là).

    @Test
    void negotiationCheckout_whenEscrowIsAlreadyActive_promotesTheBidAndStopsThePayment() {
        BidEntity bid = negotiatedBid();
        bid.setPaymentIntentId("pi_already_paid");
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        // Le filet rejoué depuis le serveur : Stripe confirme l'autorisation.
        when(paymentService.confirmBidPaymentWithinCaller(bid.getId())).thenReturn(true);

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                // Type dédié, déclaré en noRollbackFor : la promotion faite par
                // confirmBidPayment dans la même transaction doit survivre au 409.
                .isInstanceOf(com.yadony.api.payments.BidAlreadyPaidException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("bid-already-paid"));
        // Aucun second escrow ouvert : c'est bien la promotion qui débloque.
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void negotiationCheckout_whenPaymentIsNotActuallyAuthorized_proceedsNormally() {
        BidEntity bid = negotiatedBid();
        // PaymentIntent présent (sheet abandonnée) mais jamais autorisé : le
        // paiement doit rester possible, pas être confondu avec un bid déjà réglé.
        bid.setPaymentIntentId("pi_abandoned");
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentService.confirmBidPaymentWithinCaller(bid.getId())).thenReturn(false);
        when(paymentService.createEscrow(any(), eq("uid-sender")))
                .thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.negotiationCheckout("uid-sender", bid.getId());

        assertThat(resp.bidId()).isEqualTo(bid.getId());
    }

    @Test
    void negotiationCheckout_whenStripeIsUnreachable_doesNotBlockALegitimatePayment() {
        BidEntity bid = negotiatedBid();
        bid.setPaymentIntentId("pi_unknown");
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        // Incident transitoire côté Stripe : ne doit jamais se transformer en refus.
        when(paymentService.confirmBidPaymentWithinCaller(bid.getId()))
                .thenThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.BAD_GATEWAY,
                        "stripe-error", "Stripe Error", "Stripe injoignable"));
        when(paymentService.createEscrow(any(), eq("uid-sender")))
                .thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.negotiationCheckout("uid-sender", bid.getId());

        assertThat(resp.bidId()).isEqualTo(bid.getId());
    }

    @Test
    void negotiationCheckout_withoutPaymentIntent_neverCallsStripeForNothing() {
        BidEntity bid = negotiatedBid();
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentService.createEscrow(any(), eq("uid-sender")))
                .thenReturn(stubPaymentResponse());

        service.negotiationCheckout("uid-sender", bid.getId());

        // Premier paiement : rien à rattraper, aucun aller-retour Stripe supplémentaire.
        verify(paymentService, never()).confirmBidPayment(any());
    }

    @Test
    void negotiationCheckout_byAnotherUser_isForbidden() {
        BidEntity bid = negotiatedBid();
        bid.setSenderId(UUID.randomUUID());
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("forbidden"));
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void negotiationCheckout_onAnOrdinaryBid_isRejected() {
        BidEntity bid = negotiatedBid();
        bid.setNegotiatedGrossEur(null);
        bid.setNegotiatedNetEur(null);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("bid-not-negotiated"));
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void negotiationCheckout_whenTheThreadIsStillOpen_isRejected() {
        BidEntity bid = negotiatedBid();
        bid.setStatus(BidStatus.NEGOTIATING);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("bid-not-awaiting-payment"));
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    /**
     * Un accord mobile money est lui aussi en AWAITING_PAYMENT, mais se paie par le dépôt
     * pawaPay déjà créé : la carte ouvrirait un second encaissement sur le même bid. Devise
     * laissée hors zone CFA exprès — la garde CFA ne doit pas être le seul filet.
     */
    @Test
    void negotiationCheckout_onAMobileMoneyAgreement_isRejected() {
        BidEntity bid = negotiatedBid();
        bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("bid-paid-by-mobile-money"));
        verifyNoInteractions(paymentService);
    }

    /** Un accord en espèces vit en PENDING : il n'y a rien à encaisser en ligne. */
    @Test
    void negotiationCheckout_onACashAgreement_isRejected() {
        BidEntity bid = negotiatedBid();
        bid.setStatus(BidStatus.PENDING);
        bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("bid-not-awaiting-payment"));
    }

    @Test
    void negotiationCheckout_unknownBid_isNotFound() {
        UUID unknown = UUID.randomUUID();
        when(bidRepository.findByIdForUpdate(unknown)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", unknown))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("bid-not-found"));
    }

    // Lot B (revue round 3, Critical B) : negotiationCheckout appelait createEscrow sans
    // AUCUNE garde de statut d'annonce — sœur littérale de checkout(), qui en a une.
    @Test
    void negotiationCheckout_announcementRemovedByAdmin_isRejected() {
        BidEntity bid = negotiatedBid();
        announcement.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("announcement-not-active"));
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    // FLUTTER-GA : le paiement carte direct ne vérifiait pas la date limite de dépôt.
    @Test
    void checkout_afterHandoverDeadline_isRejectedBeforeAnyBidOrEscrow() {
        announcement.setTimezone("Europe/Paris");
        announcement.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1));

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("handover-deadline-passed"));
        verify(bidRepository, never()).save(any());
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void negotiationCheckout_afterHandoverDeadline_isRejectedBeforeAnyEscrow() {
        BidEntity bid = negotiatedBid();
        announcement.setTimezone("Europe/Paris");
        announcement.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("handover-deadline-passed"));
        verify(paymentService, never()).createEscrow(any(), anyString());
    }

    @Test
    void negotiationCheckout_announcementCancelled_isRejected() {
        BidEntity bid = negotiatedBid();
        announcement.setStatus(AnnouncementStatus.CANCELLED);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("announcement-not-active"));
    }

    @Test
    void negotiationCheckout_announcementCompleted_isRejected() {
        BidEntity bid = negotiatedBid();
        announcement.setStatus(AnnouncementStatus.COMPLETED);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("announcement-not-active"));
    }

    // Important (revue round 3) : FULL ne doit PAS être bloqué — un trajet partagé peut
    // légitimement se remplir entre l'attachement du fil négocié et son paiement (un
    // autre expéditeur a payé entretemps). Bloquer ce paiement serait une régression sur
    // un chemin qui fonctionnait.
    @Test
    void negotiationCheckout_announcementFull_isNotBlocked() {
        BidEntity bid = negotiatedBid();
        announcement.setStatus(AnnouncementStatus.FULL);
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
        when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.negotiationCheckout("uid-sender", bid.getId());

        assertThat(resp.bidId()).isEqualTo(bid.getId());
        verify(paymentService).createEscrow(any(), eq("uid-sender"));
    }

    @Test
    void bothCheckoutsExcludeBidAlreadyPaidFromRollback() throws NoSuchMethodException {
        // Sans cette exclusion, la promotion faite par settleIfAlreadyEscrowed est
        // annulée avec le 409 : « déjà payé » à l'écran, toujours « à payer » en base.
        for (java.lang.reflect.Method m : java.util.List.of(
                BidCheckoutService.class.getMethod("negotiationCheckout", String.class, UUID.class),
                BidCheckoutService.class.getMethod("checkout", String.class,
                        com.yadony.api.matching.dto.BidCheckoutRequest.class,
                        jakarta.servlet.http.HttpServletRequest.class))) {
            var tx = m.getAnnotation(org.springframework.transaction.annotation.Transactional.class);
            assertThat(tx).describedAs(m.getName()).isNotNull();
            assertThat(tx.noRollbackFor()).describedAs(m.getName())
                    .contains(com.yadony.api.payments.BidAlreadyPaidException.class);
        }
    }

    // Recette du 2026-09-09 : le bid carte naissait sans devise (défaut EUR de l'entité) sur
    // une annonce XOF, et Stripe recevait 6 600 « euros » pour 6 600 XOF.
    @Test
    void checkout_copiesTheAnnouncementCurrencyOnTheBid() {
        announcement.setCurrency("USD");
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse("usd"));

        service.checkout("uid-sender", req, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getCurrency()).isEqualTo("USD");
    }

    @Test
    void checkout_freezesCurrentGrid() {
        UUID gridId = UUID.randomUUID();
        when(commissionGridService.current()).thenReturn(Optional.of(
            new com.yadony.api.common.commission.CommissionGrid(
                gridId, java.time.LocalDateTime.MIN, java.util.List.of(), java.util.Map.of())));
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getCommissionGridId()).isEqualTo(gridId);
    }

    @Test
    void checkout_noGrid_leavesBidWithoutGrid() {
        when(commissionGridService.current()).thenReturn(Optional.empty());
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());

        service.checkout("uid-sender", req, httpRequest);

        assertThat(savedBid.getAllValues().get(0).getCommissionGridId()).isNull();
    }

    @Test
    void checkout_cfaAnnouncement_refusesTheCardBeforeAnyBidOrEscrow() {
        announcement.setCurrency("XOF");

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                .isEqualTo("payment-method-unavailable-for-currency"));
        verify(bidRepository, never()).save(any());
        verifyNoInteractions(paymentService);
    }

    @Test
    void checkout_awaitingMobileMoneyBid_isNotResumedByCard() {
        BidEntity awaitingDeposit = new BidEntity();
        ReflectionTestUtils.setField(awaitingDeposit, "id", UUID.randomUUID());
        awaitingDeposit.setStatus(BidStatus.AWAITING_PAYMENT);
        awaitingDeposit.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
        when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT))
            .thenReturn(Optional.of(awaitingDeposit));

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                .isEqualTo("already-bid"));
        verifyNoInteractions(paymentService);
    }

    @Test
    void checkout_announcementWithoutCard_refusesTheCardBeforeAnyBidOrEscrow() {
        announcement.setCurrency("EUR");
        announcement.setAcceptedPaymentMethods(
            java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));

        assertThatThrownBy(() -> service.checkout("uid-sender", req, httpRequest))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                .isEqualTo("card-not-accepted"));
        verify(bidRepository, never()).save(any());
        verifyNoInteractions(paymentService);
    }

    // ── Valeur estimée du colis (signature du risque de saisie douanière) ────────

    private BidCheckoutRequest withParcelValue(String parcelValue, Boolean acknowledged) {
        return new BidCheckoutRequest(announcement.getId(), new BigDecimal("2.00"), "test", "OTHER",
            "Recipient", "+221771234567", true, null, null, null, null, null, null, null, null,
            parcelValue == null ? null : new BigDecimal(parcelValue), acknowledged);
    }

    private ArgumentCaptor<BidEntity> stubNewBidAndEscrow() {
        ArgumentCaptor<BidEntity> savedBid = ArgumentCaptor.forClass(BidEntity.class);
        when(bidRepository.save(savedBid.capture())).thenAnswer(inv -> {
            BidEntity b = inv.getArgument(0);
            if (b.getId() == null) ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
            return b;
        });
        when(paymentService.createEscrow(any(CreatePaymentRequest.class), eq("uid-sender")))
            .thenReturn(stubPaymentResponse());
        return savedBid;
    }

    private BidEntity awaitingPaymentBidToResume() {
        BidEntity existing = new BidEntity();
        ReflectionTestUtils.setField(existing, "id", UUID.randomUUID());
        existing.setStatus(BidStatus.AWAITING_PAYMENT);
        existing.setCurrency("EUR");
        existing.setAwaitingPaymentExpiresAt(java.time.LocalDateTime.now().plusMinutes(10));
        existing.setParcelValueAmount(new BigDecimal("100"));
        existing.setParcelValueCurrency("EUR");
        existing.setParcelValueEur(new BigDecimal("100.0000"));
        // lenient : un refus douane tombe avant même la relecture du colis à reprendre.
        lenient().when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT))
            .thenReturn(Optional.of(existing));
        return existing;
    }

    // ── Commande en ligne accordée : jamais reprise par le formulaire classique (N1) ─────────

    private BidCheckoutRequest withShopping(com.yadony.api.matching.dto.ShoppingDetailsRequest shopping,
                                            String parcelValue) {
        return new BidCheckoutRequest(announcement.getId(), new BigDecimal("2.00"), "test", "OTHER",
            "Recipient", "+221771234567", true, null, null, null, null, null, null, null, null, shopping,
            new BigDecimal(parcelValue), null);
    }

    private static com.yadony.api.matching.dto.ShoppingDetailsRequest otherOrder() {
        return new com.yadony.api.matching.dto.ShoppingDetailsRequest("zara", "Zara",
            java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(5), null, null, java.util.List.of(), "SENDER");
    }

    @Test
    void checkout_resumingAnAgreedShoppingBid_isRejected409_withAndWithoutShoppingBlock_andNothingChanges() {
        ShoppingGate gate = mock(ShoppingGate.class);
        when(gate.classicPathEnabled()).thenReturn(true);
        service.setShoppingGate(gate);
        BidEntity agreed = awaitingPaymentBidToResume();
        agreed.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
        agreed.setParcelKind(ParcelKind.SHOPPING);
        agreed.setNegotiatedGrossEur(new BigDecimal("56.00"));

        for (BidCheckoutRequest attempt : java.util.List.of(withShopping(otherOrder(), "30"),
                withParcelValue("30", null))) {
            assertThatThrownBy(() -> service.checkout("uid-sender", attempt, httpRequest))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("shopping-agreement-pending");
                    assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                });
        }

        assertThat(agreed.getParcelKind()).isEqualTo(ParcelKind.SHOPPING);
        assertThat(agreed.getParcelValueAmount()).isEqualByComparingTo("100");
        assertThat(agreed.getParcelValueEur()).isEqualByComparingTo("100.0000");
        assertThat(agreed.getNegotiatedGrossEur()).isEqualByComparingTo("56.00");
        verify(gate, never()).recordCreation(any(), any());
        verify(paymentService, never()).createEscrow(any(), any());
        verify(bidRepository, never()).save(any());
    }

    @Test
    void checkout_resumingAShoppingBidWithoutAgreement_isResumedAsBefore() {
        ShoppingGate gate = mock(ShoppingGate.class);
        when(gate.classicPathEnabled()).thenReturn(true);
        service.setShoppingGate(gate);
        BidEntity unpaid = awaitingPaymentBidToResume();
        unpaid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
        unpaid.setParcelKind(ParcelKind.SHOPPING);
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());
        BidCheckoutRequest request = withShopping(otherOrder(), "30");

        BidCheckoutResponse resp = service.checkout("uid-sender", request, httpRequest);

        assertThat(resp.bidId()).isEqualTo(unpaid.getId());
        assertThat(unpaid.getParcelKind()).isEqualTo(ParcelKind.SHOPPING);
        assertThat(unpaid.getParcelValueAmount()).isEqualByComparingTo("30");
        verify(gate).recordCreation(unpaid, request.shopping());
        verify(paymentService).createEscrow(any(), eq("uid-sender"));
    }

    @Test
    void checkout_highValueWithoutAck_throws422CustomsRiskNotAcknowledged() {
        for (Boolean acknowledged : java.util.Arrays.asList(null, Boolean.FALSE)) {
            assertThatThrownBy(() -> service.checkout("uid-sender", withParcelValue("500.01", acknowledged), httpRequest))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged");
                });
        }
        // Refus avant tout colis et tout appel Stripe.
        verify(bidRepository, never()).save(any());
        verifyNoInteractions(paymentService);
    }

    @Test
    void checkout_highValueWithAck_savesParcelValueAndAckTimestamp() {
        ArgumentCaptor<BidEntity> savedBid = stubNewBidAndEscrow();
        java.time.LocalDateTime before = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);

        service.checkout("uid-sender", withParcelValue("1200.50", true), httpRequest);

        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("1200.50");
        assertThat(bid.getParcelValueCurrency()).isEqualTo("EUR").isEqualTo(announcement.getCurrency());
        assertThat(bid.getParcelValueEur()).isEqualByComparingTo("1200.5000");
        assertThat(bid.getCustomsRiskAcknowledgedAt())
            .isBetween(before, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
    }

    @Test
    void checkout_lowValueWithAck_savesValueAndAckTimestamp() {
        ArgumentCaptor<BidEntity> savedBid = stubNewBidAndEscrow();

        service.checkout("uid-sender", withParcelValue("80", true), httpRequest);

        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("80");
        assertThat(bid.getParcelValueCurrency()).isEqualTo("EUR");
        assertThat(bid.getParcelValueEur()).isEqualByComparingTo("80.0000");
        // L'app montre l'avertissement de saisie à toute valeur : la case cochée est enregistrée.
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isNotNull();
    }

    @Test
    void checkout_exactly500WithoutAck_accepted() {
        ArgumentCaptor<BidEntity> savedBid = stubNewBidAndEscrow();

        service.checkout("uid-sender", withParcelValue("500.00", null), httpRequest);

        // Seuil strict : 500 € pile ne demande pas la case, et aucune signature n'est enregistrée.
        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("500");
        assertThat(bid.getParcelValueEur()).isEqualByComparingTo("500.0000");
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
    }

    @Test
    void checkout_noParcelValue_legacyAccepted_fieldsNull() {
        ArgumentCaptor<BidEntity> savedBid = stubNewBidAndEscrow();

        BidCheckoutResponse resp = service.checkout("uid-sender", req, httpRequest);

        assertThat(resp.clientSecret()).isEqualTo("secret_xyz");
        BidEntity bid = savedBid.getAllValues().get(0);
        assertThat(bid.getParcelValueAmount()).isNull();
        assertThat(bid.getParcelValueCurrency()).isNull();
        assertThat(bid.getParcelValueEur()).isNull();
        assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
    }

    @Test
    void checkout_reusedAwaitingPaymentBid_updatesParcelValue() {
        BidEntity existing = awaitingPaymentBidToResume();
        when(paymentService.createEscrow(any(), eq("uid-sender"))).thenReturn(stubPaymentResponse());

        BidCheckoutResponse resp = service.checkout("uid-sender", withParcelValue("900", true), httpRequest);

        assertThat(resp.bidId()).isEqualTo(existing.getId());
        // Le colis repris porte la nouvelle déclaration (entité gérée : écrite au commit, sans save).
        assertThat(existing.getParcelValueAmount()).isEqualByComparingTo("900");
        assertThat(existing.getParcelValueCurrency()).isEqualTo("EUR");
        assertThat(existing.getParcelValueEur()).isEqualByComparingTo("900.0000");
        assertThat(existing.getCustomsRiskAcknowledgedAt()).isNotNull();
        verify(bidRepository, never()).save(any());
    }

    @Test
    void checkout_reusedAwaitingPaymentBid_highValueWithoutAck_isRefusedBeforeAnyStripeCall() {
        BidEntity existing = awaitingPaymentBidToResume();
        existing.setPaymentIntentId("pi_existing");

        assertThatThrownBy(() -> service.checkout("uid-sender", withParcelValue("900", null), httpRequest))
            .isInstanceOfSatisfying(YadonyBusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged"));
        // Ni rattrapage Stripe (confirmBidPaymentWithinCaller) ni escrow, et l'ancienne valeur reste en place.
        verifyNoInteractions(paymentService);
        assertThat(existing.getParcelValueAmount()).isEqualByComparingTo("100");
        assertThat(existing.getCustomsRiskAcknowledgedAt()).isNull();
    }

    @Test
    void negotiationCheckout_cfaBid_refusesTheCardBeforeAnyEscrow() {
        BidEntity bid = negotiatedBid();
        bid.setCurrency("XOF");
        when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));

        assertThatThrownBy(() -> service.negotiationCheckout("uid-sender", bid.getId()))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                .isEqualTo("payment-method-unavailable-for-currency"));
        verify(paymentService, never()).createEscrow(any(), anyString());
    }
}
