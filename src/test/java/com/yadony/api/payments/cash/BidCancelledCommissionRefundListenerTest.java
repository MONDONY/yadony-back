package com.yadony.api.payments.cash;

import com.yadony.api.cancellation.events.ParcelUnclaimedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import com.yadony.api.matching.events.HandoverExpiredEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BidCancelledCommissionRefundListenerTest {

    @Mock private CashCommissionService cashCommissionService;
    @Mock private BidRepository bidRepository;
    @Mock private AnnouncementRepository announcementRepository;

    private BidCancelledCommissionRefundListener listener;

    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID announcementId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        listener = new BidCancelledCommissionRefundListener(
                cashCommissionService, bidRepository, announcementRepository);
    }

    /** Annulation par le voyageur : sa commission lui est rendue comme pour toute autre annulation. */
    private BidRejectedEvent event() {
        return new BidRejectedEvent(bidId, senderId, "CANCELLED_BY_TRAVELER");
    }

    @Test
    void routesToWalletRefundWhenChargedViaWallet() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        listener.onBidRejected(event());

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-cancel-" + bidId));
        verify(cashCommissionService, never()).refundCommission(any());
    }

    /** Rattrapage : même chemin, clé dédiée, et le job sait qu'un recrédit a été demandé. */
    @Test
    void recoverRefundsAChargedWalletCommissionWithItsOwnKey() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        assertThat(listener.recover(bidId)).isTrue();

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-recovered-" + bidId));
    }

    @Test
    void recoverDoesNothingOnceTheCommissionIsNoLongerCharged() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        bid.setCommissionStatus(CommissionStatus.REFUNDED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        assertThat(listener.recover(bidId)).isFalse();

        verifyNoInteractions(cashCommissionService);
    }

    @Test
    void recoverReportsNothingWhenTheAnnouncementIsMissing() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(cashBid(CommissionChargedVia.WALLET)));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.empty());

        assertThat(listener.recover(bidId)).isFalse();

        verifyNoInteractions(cashCommissionService);
    }

    /** Règle « commission toujours rendue » : colis refusé à la remise par le voyageur. */
    @Test
    void parcelRefusedRefundsWalletCommission() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        listener.onParcelRefused(new ParcelRefusedEvent(bidId, travelerId, senderId, "Objet interdit"));

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-refused-" + bidId));
    }

    @Test
    void parcelRefusedRefundsCardCommission() {
        BidEntity bid = cashBid(CommissionChargedVia.CARD);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onParcelRefused(new ParcelRefusedEvent(bidId, travelerId, senderId, null));

        verify(cashCommissionService).refundCommission(bid);
    }

    /** Même règle quand le voyageur est absent au rendez-vous : la commission lui est rendue. */
    @Test
    void travelerNoShowRefundsWalletCommission() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        listener.onTravelerNoShow(new VoyageurNoShowEvent(bidId, travelerId, senderId, 1));

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-noshow-" + bidId));
    }

    @Test
    void routesToStripeRefundWhenChargedViaCard() {
        BidEntity bid = cashBid(CommissionChargedVia.CARD);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onBidRejected(event());

        verify(cashCommissionService).refundCommission(bid);
        verify(cashCommissionService, never()).refundCommissionToWallet(any(), any(), any());
    }

    @Test
    void ignoresNonCashBid() {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setPaymentMethod(PaymentMethod.STRIPE);
        bid.setCommissionStatus(CommissionStatus.CHARGED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onBidRejected(event());

        verify(cashCommissionService, never()).refundCommission(any());
        verify(cashCommissionService, never()).refundCommissionToWallet(any(), any(), any());
    }

    @Test
    void ignoresBidWithUnchargedCommission() {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setCommissionStatus(CommissionStatus.PENDING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onBidRejected(event());

        verify(cashCommissionService, never()).refundCommission(any());
        verify(cashCommissionService, never()).refundCommissionToWallet(any(), any(), any());
    }

    @Test
    void ignoresBidWithNullChargedVia() {
        BidEntity bid = cashBid(null);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onBidRejected(event());

        verify(cashCommissionService, never()).refundCommission(any());
        verify(cashCommissionService, never()).refundCommissionToWallet(any(), any(), any());
    }

    @Test
    void ignoresMissingBid() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        listener.onBidRejected(event());

        verifyNoInteractions(cashCommissionService);
    }

    // --- FLUTTER-QR : remise espèces jamais confirmée, sans fautif ---

    private HandoverExpiredEvent expired() {
        return new HandoverExpiredEvent(bidId, announcementId, senderId, travelerId, true);
    }

    @Test
    void handoverExpired_walletCommission_recreditedWithDedicatedKey() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        listener.onHandoverExpired(expired());

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-expired-" + bidId));
        verify(cashCommissionService, never()).refundCommission(any());
    }

    @Test
    void handoverExpired_negotiatedBid_walletRefundGoesThroughTheBid() {
        // Bid matérialisé depuis un fil : la ligne COMMISSION_DEDUCTED porte l'id du fil,
        // refundCommissionToWallet la retrouve par linkedNegotiationThreadId.
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        bid.setLinkedNegotiationThreadId(UUID.randomUUID());
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        listener.onHandoverExpired(expired());

        verify(cashCommissionService).refundCommissionToWallet(bid, travelerId, "wallet-refund-expired-" + bidId);
    }

    @Test
    void handoverExpired_cardCommission_refundedOnStripe() {
        BidEntity bid = cashBid(CommissionChargedVia.CARD);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onHandoverExpired(expired());

        verify(cashCommissionService).refundCommission(bid);
        verify(cashCommissionService, never()).refundCommissionToWallet(any(), any(), any());
    }

    @Test
    void handoverExpired_walletCommission_missingAnnouncement_noRefund() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.empty());

        listener.onHandoverExpired(expired());

        verifyNoInteractions(cashCommissionService);
    }

    // --- Colis non réclamé (shopping lot 4) ---

    private ParcelUnclaimedEvent unclaimed() {
        return new ParcelUnclaimedEvent(bidId, senderId, travelerId, UUID.randomUUID(), true);
    }

    /** Commande en ligne payée en espèces à la livraison, jamais retirée : le voyageur n'a rien encaissé. */
    @Test
    void unclaimedShoppingCashRefundsTheCommission() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        bid.setParcelKind(ParcelKind.SHOPPING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        listener.onParcelUnclaimed(unclaimed());

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-unclaimed-" + bidId));
        verify(cashCommissionService, never()).refundCommission(any());
    }

    @Test
    void unclaimedShoppingCashRefundsACardCommissionThroughStripe() {
        BidEntity bid = cashBid(CommissionChargedVia.CARD);
        bid.setParcelKind(ParcelKind.SHOPPING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        listener.onParcelUnclaimed(unclaimed());

        verify(cashCommissionService).refundCommission(bid);
        verify(cashCommissionService, never()).refundCommissionToWallet(any(), any(), any());
    }

    /** Colis ordinaire en espèces : payé à la remise, la commission reste acquise, quel que soit le marqueur reçu. */
    @Test
    void unclaimedOrdinaryCashKeepsTheCommission() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(cashBid(CommissionChargedVia.WALLET)));

        listener.onParcelUnclaimed(unclaimed());

        verifyNoInteractions(cashCommissionService);
    }

    @Test
    void unclaimedShoppingParcelPaidOnlineOrMissingLeavesTheMoneyAlone() {
        BidEntity card = cashBid(CommissionChargedVia.WALLET);
        card.setParcelKind(ParcelKind.SHOPPING);
        card.setPaymentMethod(PaymentMethod.STRIPE);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(card)).thenReturn(Optional.empty());

        listener.onParcelUnclaimed(unclaimed());
        listener.onParcelUnclaimed(unclaimed());

        verifyNoInteractions(cashCommissionService);
    }

    /** Rattrapage d'un recrédit « non réclamé » en échec : même clé que le déclencheur, jamais un second recrédit. */
    @Test
    void recoverUnclaimedRefundsWithTheTriggerKey() {
        BidEntity bid = cashBid(CommissionChargedVia.WALLET);
        bid.setParcelKind(ParcelKind.SHOPPING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement()));

        assertThat(listener.recoverUnclaimed(bidId)).isTrue();

        verify(cashCommissionService).refundCommissionToWallet(eq(bid), eq(travelerId),
                eq("wallet-refund-unclaimed-" + bidId));
    }

    @Test
    void recoverUnclaimedIgnoresAnOrdinaryCashParcel() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(cashBid(CommissionChargedVia.WALLET)));

        assertThat(listener.recoverUnclaimed(bidId)).isFalse();

        verifyNoInteractions(cashCommissionService);
    }

    // --- helpers ---

    private BidEntity cashBid(CommissionChargedVia via) {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setPaymentMethod(PaymentMethod.CASH);
        bid.setCommissionStatus(CommissionStatus.CHARGED);
        bid.setCommissionChargedVia(via);
        bid.setAnnouncementId(announcementId);
        return bid;
    }

    private AnnouncementEntity announcement() {
        AnnouncementEntity ann = new AnnouncementEntity();
        ReflectionTestUtils.setField(ann, "id", announcementId);
        ann.setTravelerId(travelerId);
        return ann;
    }
}
