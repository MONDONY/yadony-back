package com.yadony.api.messaging;

import com.yadony.api.matching.events.BidAcceptedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ConversationEventListenerTest {

    @Mock ConversationService conversationService;
    @InjectMocks ConversationEventListener listener;

    @Test
    void handleBidAccepted_delegatesToOnBidAccepted() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        BidAcceptedEvent event = new BidAcceptedEvent(bidId, senderId, travelerId, UUID.randomUUID());

        listener.handleBidAccepted(event);

        verify(conversationService).onBidAccepted(bidId, senderId, travelerId);
    }

    /** Achat en ligne : ses étapes ont leur propre écouteur, « organiser la remise » n'y a pas de sens. */
    @Test
    void handleBidAccepted_shopping_isLeftToItsOwnListener() {
        listener.handleBidAccepted(new BidAcceptedEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), false, true));
        org.mockito.Mockito.verifyNoInteractions(conversationService);
    }

    @Test
    void handleBidAccepted_doesNotThrow_whenServiceFails() {
        UUID bidId = UUID.randomUUID();
        BidAcceptedEvent event = new BidAcceptedEvent(bidId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        doThrow(new RuntimeException("firestore error")).when(conversationService)
            .onBidAccepted(any(), any(), any());

        listener.handleBidAccepted(event);
        // must not propagate
    }
}
