package com.yadony.api.messaging;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.LocalizedText;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.events.TripArrivedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TripArrivedConversationListenerTest {

    @Mock ConversationRepository conversationRepository;
    @Mock FirestoreService firestoreService;

    TripArrivedConversationListener listener;

    @BeforeEach
    void setUp() {
        listener = new TripArrivedConversationListener(conversationRepository, firestoreService,
                TestMessages.resolver(AppLanguage.EN));
    }

    @Test
    void handleTripArrived_postsSystemMessagePerBid() {
        UUID bidId = UUID.randomUUID();
        ConversationEntity conv = new ConversationEntity(bidId, UUID.randomUUID(), UUID.randomUUID(), "conv-123");
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(conv));

        listener.handleTripArrived(new TripArrivedEvent(UUID.randomUUID(),
                List.of(new TripArrivedEvent.BidTarget(bidId, UUID.randomUUID()))));

        // L'app reconnaît ces deux phrases pour poser le lien vers le suivi : « dans le suivi », « in the tracking ».
        verify(firestoreService).addSystemMessage(eq("conv-123"), eq(new LocalizedText(
                "Your traveler has arrived at the destination. Check the pickup instructions in the tracking.",
                Map.of("fr", "Votre voyageur est arrivé à destination. "
                                + "Consultez les instructions de retrait dans le suivi.",
                        "en", "Your traveler has arrived at the destination. "
                                + "Check the pickup instructions in the tracking."))));
    }

    @Test
    void handleTripArrived_noConversation_doesNothing() {
        UUID bidId = UUID.randomUUID();
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());

        listener.handleTripArrived(new TripArrivedEvent(UUID.randomUUID(),
                List.of(new TripArrivedEvent.BidTarget(bidId, UUID.randomUUID()))));

        verify(firestoreService, never()).addSystemMessage(any(), any());
    }
}
