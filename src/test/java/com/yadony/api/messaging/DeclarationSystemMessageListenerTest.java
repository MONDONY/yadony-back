package com.yadony.api.messaging;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.tracking.declaration.DeclarationStage;
import com.yadony.api.tracking.declaration.DeclarationStatus;
import com.yadony.api.tracking.declaration.events.DeclarationChangedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static com.yadony.api.messaging.SystemTextMatchers.text;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Trace des déclarations dans la conversation du colis : un message système par changement. */
@ExtendWith(MockitoExtension.class)
class DeclarationSystemMessageListenerTest {

    @Mock ConversationRepository conversationRepository;
    @Mock BidRepository bidRepository;
    @Mock FirestoreService firestoreService;

    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    private DeclarationSystemMessageListener listener(AppLanguage language) {
        return new DeclarationSystemMessageListener(conversationRepository, bidRepository, firestoreService,
                TestMessages.resolver(language));
    }

    private DeclarationChangedEvent event(DeclarationStage stage, DeclarationStatus status) {
        return new DeclarationChangedEvent(UUID.randomUUID(), bidId, stage, status, senderId);
    }

    private void conversationExists() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(
                Optional.of(new ConversationEntity(bidId, senderId, travelerId, "conv-1")));
        when(bidRepository.findPartiesById(bidId)).thenReturn(Optional.of(new BidRepository.BidParties() {
            @Override public UUID getSenderId() { return senderId; }
            @Override public UUID getTravelerId() { return travelerId; }
        }));
    }

    @Test
    void postsOneSystemMessagePerChange() {
        conversationExists();
        DeclarationSystemMessageListener listener = listener(AppLanguage.FR);

        listener.onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.PENDING));
        listener.onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.CONFIRMED));
        listener.onDeclarationChanged(event(DeclarationStage.DELIVERY, DeclarationStatus.AUTO_CONFIRMED));

        verify(firestoreService).addSystemMessage(eq("conv-1"), text("L'expéditeur dit avoir remis le colis. "
                + "Le voyageur doit confirmer sa réception dans l'app."));
        verify(firestoreService).addSystemMessage(eq("conv-1"), text("Remise confirmée : le voyageur a reçu le colis."));
        verify(firestoreService).addSystemMessage(eq("conv-1"), text("Livraison validée d'office : "
                + "l'expéditeur n'a pas répondu dans le délai."));
    }

    @Test
    void everyStatusThatTheServicePublishes_hasAText_inFrenchAndEnglish() {
        conversationExists();
        for (AppLanguage language : new AppLanguage[]{AppLanguage.FR, AppLanguage.EN}) {
            org.mockito.Mockito.clearInvocations(firestoreService);
            DeclarationSystemMessageListener listener = listener(language);
            DeclarationStatus[] notified = {DeclarationStatus.PENDING, DeclarationStatus.CONFIRMED,
                    DeclarationStatus.DENIED, DeclarationStatus.CONTESTED, DeclarationStatus.WITHDRAWN};
            for (DeclarationStatus status : notified) {
                listener.onDeclarationChanged(event(DeclarationStage.HANDOVER, status));
                listener.onDeclarationChanged(event(DeclarationStage.DELIVERY, status));
            }
            listener.onDeclarationChanged(event(DeclarationStage.DELIVERY, DeclarationStatus.AUTO_CONFIRMED));
            verify(firestoreService, org.mockito.Mockito.times(11)).addSystemMessage(
                    org.mockito.ArgumentMatchers.eq("conv-1"), any());
        }
    }

    @Test
    void messageIsWrittenInTheSendersLanguage() {
        conversationExists();

        listener(AppLanguage.EN).onDeclarationChanged(event(DeclarationStage.DELIVERY, DeclarationStatus.DENIED));

        verify(firestoreService).addSystemMessage(eq("conv-1"), text("The sender says they did not receive the parcel. "
                + "The traveler can contest or withdraw their declaration."));
    }

    @Test
    void questionAndSupersededWrite_nothing() {
        conversationExists();
        DeclarationSystemMessageListener listener = listener(AppLanguage.FR);

        listener.onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.ASKED));
        listener.onDeclarationChanged(event(DeclarationStage.DELIVERY, DeclarationStatus.ASKED));
        listener.onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED));

        verifyNoInteractions(firestoreService);
    }

    @Test
    void noConversation_noop() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());

        listener(AppLanguage.FR).onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.PENDING));

        verifyNoInteractions(firestoreService, bidRepository);
    }

    @Test
    void unknownParties_fallBackToFrench() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(
                Optional.of(new ConversationEntity(bidId, senderId, travelerId, "conv-1")));
        when(bidRepository.findPartiesById(bidId)).thenReturn(Optional.empty());

        listener(AppLanguage.FR).onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.WITHDRAWN));

        verify(firestoreService).addSystemMessage(eq("conv-1"),
                text("L'expéditeur retire sa déclaration : le colis n'a pas encore été remis."));
    }

    @Test
    void firestoreFailure_isSwallowed_neverBreaksTheCaller() {
        conversationExists();
        doThrow(new RuntimeException("Firestore down")).when(firestoreService).addSystemMessage(anyString(), any());

        assertThatNoException().isThrownBy(() ->
                listener(AppLanguage.FR).onDeclarationChanged(event(DeclarationStage.HANDOVER, DeclarationStatus.PENDING)));
    }
}
