package com.yadony.api.messaging;

import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.events.BidCardAuthorizationExpiredEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NeverAcceptedConversationListenerTest {

    @Mock ConversationRepository conversationRepository;
    @Mock BidRepository bidRepository;
    @Mock FirestoreService firestoreService;

    NeverAcceptedConversationListener listener;

    final UUID bidId = UUID.randomUUID();
    final UUID senderId = UUID.randomUUID();
    final UUID travelerId = UUID.randomUUID();
    ConversationEntity conv;

    @BeforeEach
    void setUp() {
        listener = new NeverAcceptedConversationListener(conversationRepository, bidRepository, firestoreService);
        conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        lenient().when(conversationRepository.findAllByBidId(bidId)).thenReturn(List.of(conv));
    }

    private void bidIs(BidStatus status, BidStatus cancelledFrom) {
        BidEntity bid = mock(BidEntity.class);
        lenient().when(bid.getStatus()).thenReturn(status);
        lenient().when(bid.getCancelledFromStatus()).thenReturn(cancelledFrom);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
    }

    private BidRejectedEvent rejected() {
        return new BidRejectedEvent(bidId, senderId, "REJECTED_BY_TRAVELER", null, false, BidStatus.PENDING);
    }

    @Test
    void onBidRejected_neverAccepted_marksConversationReadOnly() {
        bidIs(BidStatus.REJECTED, null);

        listener.onBidRejected(rejected());

        verify(firestoreService).markReadOnly("conv_" + bidId, "BID_NOT_ACCEPTED");
    }

    @Test
    void onBidRejected_senderCancelledPendingBid_marksConversationReadOnly() {
        bidIs(BidStatus.CANCELLED, BidStatus.PENDING);

        listener.onBidRejected(rejected());

        verify(firestoreService).markReadOnly("conv_" + bidId, "BID_NOT_ACCEPTED");
    }

    @Test
    void onBidRejected_cancelledAfterAcceptance_leavesConversationOpen() {
        bidIs(BidStatus.CANCELLED, BidStatus.ACCEPTED);

        listener.onBidRejected(rejected());

        verify(firestoreService, never()).markReadOnly(anyString(), anyString());
    }

    @Test
    void onBidRejected_noConversation_doesNothing() {
        bidIs(BidStatus.REJECTED, null);
        when(conversationRepository.findAllByBidId(bidId)).thenReturn(List.of());

        listener.onBidRejected(rejected());

        verify(firestoreService, never()).markReadOnly(anyString(), anyString());
    }

    @Test
    void onBidRejected_promotedInquiry_isLeftToRelock() {
        bidIs(BidStatus.REJECTED, null);
        ConversationEntity promoted = mock(ConversationEntity.class);
        when(promoted.getAskerId()).thenReturn(senderId);
        when(conversationRepository.findAllByBidId(bidId)).thenReturn(List.of(promoted));

        listener.onBidRejected(rejected());

        verify(firestoreService, never()).markReadOnly(anyString(), anyString());
    }

    @Test
    void onBidRejected_unknownBid_doesNothing() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        listener.onBidRejected(rejected());

        verify(firestoreService, never()).markReadOnly(anyString(), anyString());
    }

    @Test
    void onBidExpired_marksConversationReadOnly() {
        bidIs(BidStatus.EXPIRED, null);

        listener.onBidExpired(new BidExpiredOnDepartureEvent(bidId, senderId, UUID.randomUUID(), travelerId));

        verify(firestoreService).markReadOnly("conv_" + bidId, "BID_NOT_ACCEPTED");
    }

    @Test
    void onCardAuthorizationExpired_marksConversationReadOnly() {
        bidIs(BidStatus.EXPIRED, null);

        listener.onCardAuthorizationExpired(
                new BidCardAuthorizationExpiredEvent(bidId, UUID.randomUUID(), senderId, travelerId));

        verify(firestoreService).markReadOnly("conv_" + bidId, "BID_NOT_ACCEPTED");
    }

    @Test
    void onBidRejected_firestoreFailure_isSwallowed() {
        bidIs(BidStatus.REJECTED, null);
        doThrow(new RuntimeException("firestore down")).when(firestoreService).markReadOnly(anyString(), anyString());

        listener.onBidRejected(rejected());
    }
}
