package com.yadony.api.messaging;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.messaging.dto.NotifyMessageRequest;
import com.yadony.api.notifications.NotificationDispatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MessagingNotifyControllerTest {

    @Mock ConversationRepository conversationRepository;
    @Mock ConversationService conversationService;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock UserRepository userRepository;

    /** Id en base de la conversation, distinct de son identifiant Firestore ({@code conv_…}). */
    private static final UUID CONV_ID = UUID.fromString("3f2b8c1e-1a2b-4c3d-8e4f-5a6b7c8d9e0f");

    MessagingNotifyController controller;

    @BeforeEach
    void setUp() {
        controller = new MessagingNotifyController(
                conversationRepository, conversationService, notificationDispatcher, userRepository);
        ReflectionTestUtils.setField(controller, "internalSecret", "test-secret");
    }

    @Test
    void notify_returns401_whenSecretMissing() {
        var req = new NotifyMessageRequest("conv_1", "uid-1", "hello");
        assertThatThrownBy(() -> controller.notify(null, req))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(ex -> {
                var e = (YadonyBusinessException) ex;
                assert e.getStatus().value() == 401;
            });
    }

    @Test
    void notify_returns401_whenSecretWrong() {
        var req = new NotifyMessageRequest("conv_1", "uid-1", "hello");
        assertThatThrownBy(() -> controller.notify("wrong-secret", req))
            .isInstanceOf(YadonyBusinessException.class)
            .satisfies(ex -> {
                var e = (YadonyBusinessException) ex;
                assert e.getStatus().value() == 401;
            });
    }

    @Test
    void notify_dispatchesNotification_whenValidSecret() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));

        controller.notify("test-secret",
            new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        verify(notificationDispatcher).sendMessageNotification(
            eq(senderId), eq(travelerId), eq("uid-sender"), eq("Hello!"), eq(CONV_ID.toString()), eq(false));
    }

    /**
     * Le push porte l'id en base, celui de {@code GET /conversations/{id}} : l'app n'ouvre une
     * conversation que sur un UUID. Avec l'identifiant Firestore, toucher la notification
     * ouvrait la liste des messages au lieu du message reçu.
     */
    @Test
    void notify_pushCarriesTheDatabaseId_notTheFirestoreId() {
        var conv = new ConversationEntity(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));

        controller.notify("test-secret", new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        var pushedId = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(notificationDispatcher).sendMessageNotification(
            any(), any(), any(), any(), pushedId.capture(), anyBoolean());
        org.assertj.core.api.Assertions.assertThat(pushedId.getValue()).isEqualTo(CONV_ID.toString());
    }

    @Test
    void notify_returnsRecipientUid_soTheFunctionCanCreditUnreadWithoutFirestoreDoc() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));
        when(notificationDispatcher.sendMessageNotification(any(), any(), any(), any(), any(), anyBoolean()))
            .thenReturn("uid-recipient");

        var response = controller.notify("test-secret",
            new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        assert response.getStatusCode().value() == 200;
        assert "uid-recipient".equals(response.getBody().recipientFirebaseUid());
    }

    @Test
    void notify_repairsMissingFirestoreDocument() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));

        controller.notify("test-secret",
            new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        verify(conversationService).ensureFirestoreDocument(conv);
    }

    @Test
    void notify_deletedConversation_isTreatedAsClosed_noRepairNoWriteNoPush() {
        UUID asker = UUID.randomUUID(), owner = UUID.randomUUID();
        var conv = inquiry(asker, owner);
        conv.setDeletedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));

        var response = controller.notify("test-secret", new NotifyMessageRequest("conv_inq_1", "uid-asker", "Salut"));

        org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value()).isEqualTo(200);
        org.assertj.core.api.Assertions.assertThat(response.getBody().recipientFirebaseUid()).isNull();
        verifyNoInteractions(conversationService, notificationDispatcher, userRepository);
        verify(conversationRepository, never()).markInquiryActivity(any(), any());
        verify(conversationRepository, never()).markInquiryFirstMessage(any(), any());
        verify(conversationRepository, never()).markTravelerMessaged(any(), any());
    }

    // ── Messagerie avant réservation (INQUIRY) ───────────────────────────────

    private ConversationEntity inquiry(UUID askerId, UUID ownerId) {
        var conv = ConversationEntity.forInquiry(askerId, UUID.randomUUID(), ownerId, "conv_inq_1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_inq_1")).thenReturn(Optional.of(conv));
        return conv;
    }

    private UserEntity userWithId(String uid, UUID id) {
        var u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirebaseUid(uid);
        when(userRepository.findByFirebaseUid(uid)).thenReturn(Optional.of(u));
        return u;
    }

    @Test
    void notify_inquiryMessageFromAsker_datesFirstMessageThenActivity() {
        UUID asker = UUID.randomUUID(), owner = UUID.randomUUID();
        var conv = inquiry(asker, owner);
        userWithId("uid-asker", asker);

        controller.notify("test-secret", new NotifyMessageRequest("conv_inq_1", "uid-asker", "Salut"));

        var order = inOrder(conversationRepository);
        order.verify(conversationRepository).markInquiryFirstMessage(eq(conv.getId()), any());
        order.verify(conversationRepository).markInquiryActivity(eq(conv.getId()), any());
    }

    @Test
    void notify_inquiryMessageFromOwner_onlyUpdatesActivity() {
        UUID asker = UUID.randomUUID(), owner = UUID.randomUUID();
        var conv = inquiry(asker, owner);
        userWithId("uid-owner", owner);

        controller.notify("test-secret", new NotifyMessageRequest("conv_inq_1", "uid-owner", "Oui"));

        verify(conversationRepository).markInquiryActivity(eq(conv.getId()), any());
        verify(conversationRepository, never()).markInquiryFirstMessage(any(), any());
    }

    @Test
    void notify_inquiryWriteFailures_areIndependent_andNeverBlockTheNotification() {
        UUID asker = UUID.randomUUID(), owner = UUID.randomUUID();
        var conv = inquiry(asker, owner);
        userWithId("uid-asker", asker);
        when(conversationRepository.markInquiryFirstMessage(eq(conv.getId()), any()))
            .thenThrow(new RuntimeException("db down"));

        controller.notify("test-secret", new NotifyMessageRequest("conv_inq_1", "uid-asker", "Salut"));

        // La panne de la première écriture n'empêche ni la seconde ni la notification.
        verify(conversationRepository).markInquiryActivity(eq(conv.getId()), any());
        verify(notificationDispatcher).sendMessageNotification(any(), any(), eq("uid-asker"), eq("Salut"),
            eq(CONV_ID.toString()), eq(false));
    }

    @Test
    void notify_inquiryActivityFailure_isSwallowed() {
        UUID asker = UUID.randomUUID(), owner = UUID.randomUUID();
        var conv = inquiry(asker, owner);
        userWithId("uid-owner", owner);
        when(conversationRepository.markInquiryActivity(eq(conv.getId()), any()))
            .thenThrow(new RuntimeException("db down"));

        controller.notify("test-secret", new NotifyMessageRequest("conv_inq_1", "uid-owner", "Oui"));

        verify(notificationDispatcher).sendMessageNotification(any(), any(), eq("uid-owner"), eq("Oui"),
            eq(CONV_ID.toString()), eq(false));
    }

    // ── Lot B : défense en profondeur — expéditeur muté ──────────────────────

    /**
     * Filet, pas le blocage principal (la règle Firestore l'est) : si un message
     * d'un expéditeur muté arrive quand même jusqu'à ce endpoint, on n'envoie pas
     * la notification au destinataire.
     */
    @Test
    void notify_skipsNotification_whenSenderIsMessagingMuted() throws Exception {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));

        UserEntity mutedSender = new UserEntity();
        setField(mutedSender, "messagingMutedUntil", Instant.now().plusSeconds(3600));
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(mutedSender));

        var response = controller.notify("test-secret",
                new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        assert response.getStatusCode().value() == 200;
        verify(notificationDispatcher, never()).sendMessageNotification(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void notify_sendsNotification_whenSenderMuteHasExpired() throws Exception {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));

        UserEntity previouslyMutedSender = new UserEntity();
        setField(previouslyMutedSender, "messagingMutedUntil", Instant.now().minusSeconds(3600));
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(previouslyMutedSender));

        controller.notify("test-secret",
                new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        verify(notificationDispatcher).sendMessageNotification(
                eq(senderId), eq(travelerId), eq("uid-sender"), eq("Hello!"), eq(CONV_ID.toString()), eq(false));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    // ── Lot 3C : conversation voyageur ↔ destinataire ──────────────────────

    @Test
    void notify_recipientConversation_pushesTheOtherParticipant() {
        UUID recipientId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = ConversationEntity.forRecipient(UUID.randomUUID(), recipientId, travelerId, "rconv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("rconv_bid1")).thenReturn(Optional.of(conv));

        controller.notify("test-secret", new NotifyMessageRequest("rconv_bid1", "uid-traveler", "Bonjour"));

        verify(notificationDispatcher).sendMessageNotification(
            eq(recipientId), eq(travelerId), eq("uid-traveler"), eq("Bonjour"), eq(CONV_ID.toString()), eq(false));
    }

    @Test
    void notify_closedRecipientConversation_noPushAndNoUnreadCredit() {
        var conv = ConversationEntity.forRecipient(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "rconv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        conv.close(java.time.LocalDateTime.now());
        when(conversationRepository.findByFirestoreConversationId("rconv_bid1")).thenReturn(Optional.of(conv));

        var response = controller.notify("test-secret",
            new NotifyMessageRequest("rconv_bid1", "uid-traveler", "Bonjour"));

        assert response.getBody().recipientFirebaseUid() == null;
        verifyNoInteractions(notificationDispatcher);
        verify(conversationService, never()).ensureFirestoreDocument(any());
    }

    // ── FLUTTER-CM : sourdine par participant ───────────────────────────────

    private static UserEntity userWithId(UUID id) throws Exception {
        UserEntity u = new UserEntity();
        Field f = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(u, id);
        return u;
    }

    @Test
    void notify_recipientMuted_dispatchesWithPushMuted_andStillReturnsRecipientUid() throws Exception {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        conv.muteNotificationsForUser(travelerId);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(userWithId(senderId)));
        when(notificationDispatcher.sendMessageNotification(any(), any(), any(), any(), any(), anyBoolean()))
            .thenReturn("uid-traveler");

        var response = controller.notify("test-secret",
            new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        verify(notificationDispatcher).sendMessageNotification(
            eq(senderId), eq(travelerId), eq("uid-sender"), eq("Hello!"), eq(CONV_ID.toString()), eq(true));
        // L'UID reste renvoyé : la Cloud Function crédite toujours les non-lus.
        assert "uid-traveler".equals(response.getBody().recipientFirebaseUid());
    }

    @Test
    void notify_senderMutedOwnCopy_doesNotAffectPushToTheOtherParticipant() throws Exception {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        // C'est l'auteur du message qui a mis le fil en sourdine, pas le destinataire.
        conv.muteNotificationsForUser(senderId);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(userWithId(senderId)));

        controller.notify("test-secret", new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello!"));

        verify(notificationDispatcher).sendMessageNotification(
            eq(senderId), eq(travelerId), eq("uid-sender"), eq("Hello!"), eq(CONV_ID.toString()), eq(false));
    }

    @Test
    void notify_travelerWritesToMutedRecipientConversation_pushMutedForParticipantA() throws Exception {
        UUID recipientId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = ConversationEntity.forRecipient(UUID.randomUUID(), recipientId, travelerId, "rconv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        conv.muteNotificationsForUser(recipientId);
        when(conversationRepository.findByFirestoreConversationId("rconv_bid1")).thenReturn(Optional.of(conv));
        when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(userWithId(travelerId)));

        controller.notify("test-secret", new NotifyMessageRequest("rconv_bid1", "uid-traveler", "Bonjour"));

        verify(notificationDispatcher).sendMessageNotification(
            eq(recipientId), eq(travelerId), eq("uid-traveler"), eq("Bonjour"), eq(CONV_ID.toString()), eq(true));
    }

    // ── FLUTTER-E2 : preuve de contact du voyageur ──

    @Test
    void notify_messageDuVoyageur_marqueLaPreuveDeContact() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));
        UserEntity traveler = new UserEntity();
        ReflectionTestUtils.setField(traveler, "id", travelerId);
        when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(traveler));

        controller.notify("test-secret", new NotifyMessageRequest("conv_bid1", "uid-traveler", "J'arrive"));

        verify(conversationRepository).markTravelerMessaged(eq(conv.getId()), any());
    }

    @Test
    void notify_messageDeLExpediteur_neMarquePas_etEchecDuMarquageNeBloquePas() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var conv = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, "conv_bid1");
        ReflectionTestUtils.setField(conv, "id", CONV_ID);
        when(conversationRepository.findByFirestoreConversationId("conv_bid1")).thenReturn(Optional.of(conv));
        UserEntity sender = new UserEntity();
        ReflectionTestUtils.setField(sender, "id", senderId);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));

        controller.notify("test-secret", new NotifyMessageRequest("conv_bid1", "uid-sender", "Hello"));
        verify(conversationRepository, never()).markTravelerMessaged(any(), any());

        UserEntity traveler = new UserEntity();
        ReflectionTestUtils.setField(traveler, "id", travelerId);
        when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(traveler));
        when(conversationRepository.markTravelerMessaged(any(), any())).thenThrow(new RuntimeException("db"));
        controller.notify("test-secret", new NotifyMessageRequest("conv_bid1", "uid-traveler", "Hello"));
        verify(notificationDispatcher, times(2)).sendMessageNotification(any(), any(), any(), any(), any(), anyBoolean());
    }
}
