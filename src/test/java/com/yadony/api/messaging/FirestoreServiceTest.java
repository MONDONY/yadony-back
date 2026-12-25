package com.yadony.api.messaging;

import com.google.api.core.ApiFuture;
import com.google.api.core.ApiFutures;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.WriteResult;
import com.yadony.api.common.i18n.LocalizedText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FirestoreServiceTest {

    private static final LocalizedText PAID = new LocalizedText("Payé", Map.of("fr", "Payé", "en", "Paid"));

    /** {@code body} reste lu par les anciennes apps ; les nouvelles prennent la langue du lecteur. */
    @Test
    void addSystemMessage_writesEveryLanguageBesideTheDefaultText() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_x")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.add(org.mockito.ArgumentMatchers.<Map<String, Object>>any()))
                .thenReturn(ApiFutures.immediateFuture(mock(DocumentReference.class)));

        new FirestoreService(firestore).addSystemMessage("conv_x", PAID);

        ArgumentCaptor<Map<String, Object>> doc = ArgumentCaptor.captor();
        verify(messages).add(doc.capture());
        assertThat(doc.getValue()).containsEntry("type", "SYSTEM").containsEntry("body", "Payé")
                .containsEntry("bodyByLanguage", Map.of("fr", "Payé", "en", "Paid"))
                .containsEntry("senderId", SystemMessages.SENDER_ID).containsKey("sentAt");
    }

    @Test
    void createConversation_doesNotThrow_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        service.createConversation("conv_test", Map.of("key", "val"));
    }

    @Test
    void addSystemMessage_doesNotThrow_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        service.addSystemMessage("conv_test", PAID);
    }

    @Test
    void updateLastMessage_doesNotThrow_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        service.updateLastMessage("conv_test", "preview", "2026-04-29T10:00:00Z");
    }

    @Test
    void softDeleteMessage_doesNotThrow_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        service.softDeleteMessage("conv_test", "msg_001");
    }

    @Test
    void setMessagingMute_doesNotThrow_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        service.setMessagingMute("fb-uid-123", Instant.now().plusSeconds(3600));
    }

    @Test
    void clearMessagingMute_doesNotThrow_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        service.clearMessagingMute("fb-uid-123");
    }

    // ── FLUTTER-QQ : lecture seule après absence confirmée de l'expéditeur ──────

    @Test
    void markReadOnly_doesNotThrow_whenFirestoreIsNull() {
        new FirestoreService(null).markReadOnly("conv_test", "SENDER_NO_SHOW");
    }

    @Test
    void markReadOnly_writesReadOnlyAtAndReason_onConversationDocument() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(collection);
        when(collection.document("conv_ro")).thenReturn(document);
        ApiFuture<WriteResult> future = ApiFutures.immediateFuture(mock(WriteResult.class));
        when(document.update(org.mockito.ArgumentMatchers.eq("readOnlyAt"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("readOnlyReason"), org.mockito.ArgumentMatchers.eq("SENDER_NO_SHOW")))
                .thenReturn(future);

        new FirestoreService(firestore).markReadOnly("conv_ro", "SENDER_NO_SHOW");

        ArgumentCaptor<Object> at = ArgumentCaptor.forClass(Object.class);
        verify(document).update(org.mockito.ArgumentMatchers.eq("readOnlyAt"), at.capture(),
                org.mockito.ArgumentMatchers.eq("readOnlyReason"), org.mockito.ArgumentMatchers.eq("SENDER_NO_SHOW"));
        assertThat(Instant.parse((String) at.getValue())).isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void addSystemMessageOnce_createsTheDocumentUnderItsId_andIgnoresAReplay() {
        new FirestoreService(null).addSystemMessageOnce("conv_x", "shopping-settled", PAID);

        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_x")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("shopping-settled")).thenReturn(message);
        when(message.create(org.mockito.ArgumentMatchers.<Map<String, Object>>any()))
                .thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)))
                .thenReturn(ApiFutures.immediateFailedFuture(new com.google.api.gax.rpc.AlreadyExistsException(
                        new RuntimeException("exists"),
                        com.google.api.gax.grpc.GrpcStatusCode.of(io.grpc.Status.Code.ALREADY_EXISTS), false)))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("panne")));
        FirestoreService service = new FirestoreService(firestore);

        service.addSystemMessageOnce("conv_x", "shopping-settled", PAID);
        service.addSystemMessageOnce("conv_x", "shopping-settled", PAID);

        ArgumentCaptor<Map<String, Object>> doc = ArgumentCaptor.captor();
        verify(message, org.mockito.Mockito.times(2)).create(doc.capture());
        assertThat(doc.getValue()).containsEntry("type", "SYSTEM").containsEntry("body", "Payé")
                .containsEntry("bodyByLanguage", Map.of("fr", "Payé", "en", "Paid"))
                .containsEntry("senderId", SystemMessages.SENDER_ID).containsKey("sentAt");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.addSystemMessageOnce("conv_x", "shopping-settled", PAID))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void setChatPhoneSharing_doesNotThrow_whenFirestoreIsNull() {
        new FirestoreService(null).setChatPhoneSharing(true);
    }

    @Test
    void setChatPhoneSharing_writesPhoneSharingOnConfigChatDocument() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        when(firestore.collection("config")).thenReturn(collection);
        when(collection.document("chat")).thenReturn(document);
        ApiFuture<WriteResult> future = ApiFutures.immediateFuture(mock(WriteResult.class));
        when(document.set(org.mockito.ArgumentMatchers.<Map<String, Object>>any(),
                org.mockito.ArgumentMatchers.any(com.google.cloud.firestore.SetOptions.class))).thenReturn(future);

        new FirestoreService(firestore).setChatPhoneSharing(true);

        verify(document).set(org.mockito.ArgumentMatchers.eq(Map.<String, Object>of("phoneSharing", true)),
                org.mockito.ArgumentMatchers.any(com.google.cloud.firestore.SetOptions.class));
    }

    @Test
    void setChatPhoneSharing_failure_isRaised() {
        Firestore firestore = mock(Firestore.class);
        when(firestore.collection("config")).thenThrow(new IllegalStateException("down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new FirestoreService(firestore).setChatPhoneSharing(false))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("setChatPhoneSharing");
    }

    @Test
    void markReadOnly_failure_isRaised() {
        Firestore firestore = mock(Firestore.class);
        when(firestore.collection("conversations")).thenThrow(new IllegalStateException("down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new FirestoreService(firestore).markReadOnly("conv_ro", "SENDER_NO_SHOW"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("markReadOnly");
    }

    @Test
    void updateConversation_doesNotThrow_whenFirestoreIsNull() {
        new FirestoreService(null).updateConversation("conv_x", Map.of("kind", "SENDER_TRAVELER"));
    }

    @Test
    void updateConversation_updatesTheParentDocumentFields() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(collection);
        when(collection.document("conv_up")).thenReturn(document);
        Map<String, Object> fields = Map.of("kind", "SENDER_TRAVELER", "quotaLifted", true);
        when(document.update(fields)).thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)));

        new FirestoreService(firestore).updateConversation("conv_up", fields);

        verify(document).update(fields);
    }

    // ── readConversation : rattrapage base ↔ Firestore des fils de questions ────

    @Test
    void readConversation_isEmpty_whenFirestoreIsDisabled() {
        assertThat(new FirestoreService(null).readConversation("conv_x")).isEmpty();
    }

    private static Firestore parentDocument(boolean exists, Map<String, Object> data) {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        com.google.cloud.firestore.DocumentSnapshot snap = mock(com.google.cloud.firestore.DocumentSnapshot.class);
        when(firestore.collection("conversations")).thenReturn(collection);
        when(collection.document("conv_r")).thenReturn(document);
        when(document.get()).thenReturn(ApiFutures.immediateFuture(snap));
        when(snap.exists()).thenReturn(exists);
        if (exists) {
            when(snap.getData()).thenReturn(data);
        }
        return firestore;
    }

    @Test
    void readConversation_returnsTheParentFields() {
        Map<String, Object> data = Map.of("kind", "INQUIRY", "quotaLifted", false);

        assertThat(new FirestoreService(parentDocument(true, data)).readConversation("conv_r")).contains(data);
    }

    @Test
    void readConversation_isEmpty_whenTheParentIsAbsent() {
        assertThat(new FirestoreService(parentDocument(false, null)).readConversation("conv_r")).isEmpty();
    }

    @Test
    void readConversation_existingParentWithoutData_isAnEmptyMap_notAbsent() {
        assertThat(new FirestoreService(parentDocument(true, null)).readConversation("conv_r")).contains(Map.of());
    }

    @Test
    void readConversation_failure_isRaised_neverMistakenForAnAbsentParent() {
        Firestore firestore = mock(Firestore.class);
        when(firestore.collection("conversations")).thenThrow(new IllegalStateException("down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new FirestoreService(firestore).readConversation("conv_r"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("readConversation");
    }

    @Test
    void updateConversation_failure_isRaised() {
        Firestore firestore = mock(Firestore.class);
        when(firestore.collection("conversations")).thenThrow(new IllegalStateException("down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new FirestoreService(firestore).updateConversation("conv_up", Map.of("a", 1)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("updateConversation");
    }

    // ── Lot B : coupure de messagerie — moderation/{firebaseUid} ────────────────

    @Test
    void setMessagingMute_writesModerationDoc_keyedOnFirebaseUid_notPostgresUuid() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        when(firestore.collection("moderation")).thenReturn(collection);
        // UID Firebase réaliste (pas un UUID) : un document keyé sur l'UUID Postgres
        // ne matcherait jamais rien pour la règle Firestore, qui ne voit que
        // request.auth.uid.
        String firebaseUid = "fbUidNotAUuid123456789";
        when(collection.document(firebaseUid)).thenReturn(document);
        ApiFuture<WriteResult> future = ApiFutures.immediateFuture(mock(WriteResult.class));
        when(document.set(anyMap())).thenReturn(future);

        var service = new FirestoreService(firestore);
        service.setMessagingMute(firebaseUid, Instant.now().plusSeconds(3600));

        verify(collection).document(firebaseUid);
        verify(document).set(anyMap());
    }

    /**
     * Point d'attention 2 du brief Task 4 : la règle Firestore est fail-open sur le
     * type — si {@code messagingMutedUntil} n'est pas un Timestamp Firestore, le mute
     * ne s'applique pas du tout, silencieusement. Toutes les autres dates de ce fichier
     * (sentAt, deletedAt, lastMessageAt) sont écrites en chaîne ISO : cette assertion sur
     * le TYPE réel écrit est indispensable pour ne pas retomber dans ce piège.
     */
    @Test
    void setMessagingMute_writesMessagingMutedUntilAsFirestoreTimestamp_notIsoString() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        when(firestore.collection("moderation")).thenReturn(collection);
        when(collection.document("fb-uid-123")).thenReturn(document);
        ApiFuture<WriteResult> future = ApiFutures.immediateFuture(mock(WriteResult.class));
        when(document.set(anyMap())).thenReturn(future);

        var service = new FirestoreService(firestore);
        // Tronqué à la milliseconde : com.google.cloud.Timestamp passe par java.util.Date,
        // qui ne porte pas la précision nanoseconde — non pertinent pour une durée de mute
        // exprimée en heures, mais l'égalité exacte du test doit en tenir compte.
        Instant until = Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        service.setMessagingMute("fb-uid-123", until);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(document).set(captor.capture());
        Object writtenValue = captor.getValue().get("messagingMutedUntil");

        assertThat(writtenValue)
                .as("messagingMutedUntil doit être un com.google.cloud.Timestamp Firestore,"
                        + " jamais une chaîne ISO — sinon la règle fail-open laisse le mute inopérant")
                .isInstanceOf(Timestamp.class)
                .isNotInstanceOf(String.class);
        assertThat(((Timestamp) writtenValue).toDate().toInstant()).isEqualTo(until);
    }

    @Test
    void clearMessagingMute_deletesModerationDoc_keyedOnFirebaseUid() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference collection = mock(CollectionReference.class);
        DocumentReference document = mock(DocumentReference.class);
        when(firestore.collection("moderation")).thenReturn(collection);
        when(collection.document("fb-uid-123")).thenReturn(document);
        ApiFuture<WriteResult> future = ApiFutures.immediateFuture(mock(WriteResult.class));
        when(document.delete()).thenReturn(future);

        var service = new FirestoreService(firestore);
        service.clearMessagingMute("fb-uid-123");

        verify(collection).document("fb-uid-123");
        verify(document).delete();
    }
    // ── Restauration d'un message supprime par un admin ──────────────────────

    private DocumentReference messageRef(Firestore firestore) {
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("msg_1")).thenReturn(message);
        return message;
    }

    private static com.google.cloud.firestore.DocumentSnapshot snapshot(boolean exists, Object deletedAt) {
        com.google.cloud.firestore.DocumentSnapshot snap = mock(com.google.cloud.firestore.DocumentSnapshot.class);
        when(snap.exists()).thenReturn(exists);
        if (exists) {
            when(snap.get("deletedAt")).thenReturn(deletedAt);
        }
        return snap;
    }

    @Test
    void restoreMessage_deletedMessage_removesDeletedAt_andReportsRestored() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        var snap = snapshot(true, "2026-09-01T10:00:00Z");
        when(message.get()).thenReturn(ApiFutures.immediateFuture(snap));
        when(message.update(org.mockito.ArgumentMatchers.eq("deletedAt"), org.mockito.ArgumentMatchers.any()))
                .thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)));

        var outcome = new FirestoreService(firestore).restoreMessage("conv_1", "msg_1");

        assertThat(outcome).isEqualTo(FirestoreService.MessageRestoreOutcome.RESTORED);
        verify(message).update("deletedAt", com.google.cloud.firestore.FieldValue.delete());
    }

    @Test
    void restoreMessage_notDeleted_reportsNotDeleted_withoutWriting() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        var snap = snapshot(true, null);
        when(message.get()).thenReturn(ApiFutures.immediateFuture(snap));

        var outcome = new FirestoreService(firestore).restoreMessage("conv_1", "msg_1");

        assertThat(outcome).isEqualTo(FirestoreService.MessageRestoreOutcome.NOT_DELETED);
        org.mockito.Mockito.verify(message, org.mockito.Mockito.never())
                .update(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void restoreMessage_unknownMessage_reportsNotFound() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        var snap = snapshot(false, null);
        when(message.get()).thenReturn(ApiFutures.immediateFuture(snap));

        assertThat(new FirestoreService(firestore).restoreMessage("conv_1", "msg_1"))
                .isEqualTo(FirestoreService.MessageRestoreOutcome.NOT_FOUND);
    }

    @Test
    void restoreMessage_firestoreDisabled_reportsNotFound() {
        assertThat(new FirestoreService(null).restoreMessage("conv_1", "msg_1"))
                .isEqualTo(FirestoreService.MessageRestoreOutcome.NOT_FOUND);
    }

    @Test
    void restoreMessage_firestoreFailure_isWrapped() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        when(message.get()).thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("down")));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> new FirestoreService(firestore).restoreMessage("conv_1", "msg_1"));
    }

    // ── Lecture d'un message signalé (auteur, déjà supprimé ?) ─────────────────

    @Test
    void findMessage_firestoreDesactive_vide() {
        assertThat(new FirestoreService(null).findMessage("conv_1", "msg_1")).isEmpty();
    }

    @Test
    void findMessage_messageExistant_auteurEtSuppression() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        var snap = snapshot(true, "2026-09-01T10:00:00Z");
        when(snap.getString("senderId")).thenReturn("user-uuid");
        when(message.get()).thenReturn(ApiFutures.immediateFuture(snap));

        var found = new FirestoreService(firestore).findMessage("conv_1", "msg_1");

        assertThat(found).contains(new FirestoreService.MessageSnapshot("user-uuid", true));
    }

    @Test
    void findMessage_messageInconnu_vide() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        var snap = snapshot(false, null);
        when(message.get()).thenReturn(ApiFutures.immediateFuture(snap));

        assertThat(new FirestoreService(firestore).findMessage("conv_1", "msg_1")).isEmpty();
    }

    @Test
    void findMessage_erreurFirestore_videSansPropager() {
        Firestore firestore = mock(Firestore.class);
        DocumentReference message = messageRef(firestore);
        when(message.get()).thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("down")));

        assertThat(new FirestoreService(firestore).findMessage("conv_1", "msg_1")).isEmpty();
    }

    // ── FLUTTER-B4 : message photo écrit par le serveur ─────────────────────────

    @Test
    void addImageMessage_throws_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.addImageMessage(
                "conv_1", "msg1", "uid", "k", "t", "u", null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void addImageMessage_writesExactFields_underFixedDocumentId() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("Msg123")).thenReturn(message);
        when(message.set(anyMap())).thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)));

        new FirestoreService(firestore).addImageMessage("conv_1", "Msg123", "fbUid42",
                "messaging/conv_1/Msg123_full.jpg", "messaging/conv_1/Msg123_thumb.jpg",
                "https://api.example/api/v1/conversations/c/messages/Msg123/image", "Reply9");

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(message).set(captor.capture());
        Map<String, Object> written = captor.getValue();
        assertThat(written).containsOnlyKeys("senderId", "body", "type", "imageKey", "thumbKey", "imageUrl",
                "sentAt", "readAt", "replyToId");
        assertThat(written.get("senderId")).isEqualTo("fbUid42");
        assertThat(written.get("body")).isNull();
        assertThat(written.get("type")).isEqualTo("IMAGE");
        assertThat(written.get("imageKey")).isEqualTo("messaging/conv_1/Msg123_full.jpg");
        assertThat(written.get("thumbKey")).isEqualTo("messaging/conv_1/Msg123_thumb.jpg");
        assertThat(written.get("imageUrl"))
                .isEqualTo("https://api.example/api/v1/conversations/c/messages/Msg123/image");
        assertThat(written.get("readAt")).isNull();
        assertThat(written.get("replyToId")).isEqualTo("Reply9");
        assertThat(Instant.parse((String) written.get("sentAt"))).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void addImageMessage_omitsReplyToId_whenAbsent_andWrapsFailures() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("Msg123")).thenReturn(message);
        when(message.set(anyMap()))
                .thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)))
                .thenReturn(ApiFutures.immediateFailedFuture(new RuntimeException("down")));
        var service = new FirestoreService(firestore);

        service.addImageMessage("conv_1", "Msg123", "uid", "k", "t", "u", null);
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(message).set(captor.capture());
        assertThat(captor.getValue()).doesNotContainKey("replyToId");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.addImageMessage("conv_1", "Msg123", "uid", "k", "t", "u", null))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("addImageMessage");
    }

    @Test
    void markImageExpired_setsFlag_andNeverThrows() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("Msg123")).thenReturn(message);
        when(message.update("imageExpired", true))
                .thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)))
                .thenReturn(ApiFutures.immediateFailedFuture(new RuntimeException("no doc")));
        var service = new FirestoreService(firestore);

        service.markImageExpired("conv_1", "Msg123");
        service.markImageExpired("conv_1", "Msg123");
        new FirestoreService(null).markImageExpired("conv_1", "Msg123");

        verify(message, org.mockito.Mockito.times(2)).update("imageExpired", true);
    }

    // ── YADO-2249 : message vocal écrit par le serveur ──────────────────────────

    @Test
    void addVoiceMessage_throws_whenFirestoreIsNull() {
        var service = new FirestoreService(null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.addVoiceMessage(
                "conv_1", "msg1", "uid", "k", 12_000, "u", null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void addVoiceMessage_writesExactFields_underFixedDocumentId() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("Msg123")).thenReturn(message);
        when(message.set(anyMap())).thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)));

        new FirestoreService(firestore).addVoiceMessage("conv_1", "Msg123", "fbUid42",
                "messaging/conv_1/Msg123_voice.m4a", 12_000,
                "https://api.example/api/v1/conversations/c/messages/Msg123/voice", "Reply9");

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(message).set(captor.capture());
        Map<String, Object> written = captor.getValue();
        assertThat(written).containsOnlyKeys("senderId", "body", "type", "voiceKey", "voiceDurationMs", "voiceUrl",
                "sentAt", "readAt", "replyToId");
        assertThat(written.get("senderId")).isEqualTo("fbUid42");
        assertThat(written.get("type")).isEqualTo("VOICE");
        // Texte de repli : une ancienne version de l'app range un type inconnu en bulle de texte.
        assertThat(written.get("body")).isEqualTo(FirestoreService.VOICE_PREVIEW);
        assertThat(written.get("voiceKey")).isEqualTo("messaging/conv_1/Msg123_voice.m4a");
        assertThat(written.get("voiceDurationMs")).isEqualTo(12_000);
        assertThat(written.get("voiceUrl"))
                .isEqualTo("https://api.example/api/v1/conversations/c/messages/Msg123/voice");
        assertThat(written.get("readAt")).isNull();
        assertThat(written.get("replyToId")).isEqualTo("Reply9");
        assertThat(Instant.parse((String) written.get("sentAt"))).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void addVoiceMessage_omitsReplyToId_whenAbsent_andWrapsFailures() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("Msg123")).thenReturn(message);
        when(message.set(anyMap()))
                .thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)))
                .thenReturn(ApiFutures.immediateFailedFuture(new RuntimeException("down")));
        var service = new FirestoreService(firestore);

        service.addVoiceMessage("conv_1", "Msg123", "uid", "k", 5_000, "u", null);
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(message).set(captor.capture());
        assertThat(captor.getValue()).doesNotContainKey("replyToId");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                service.addVoiceMessage("conv_1", "Msg123", "uid", "k", 5_000, "u", null))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("addVoiceMessage");
    }

    @Test
    void markVoiceExpired_setsFlag_andNeverThrows() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference conversation = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        DocumentReference message = mock(DocumentReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_1")).thenReturn(conversation);
        when(conversation.collection("messages")).thenReturn(messages);
        when(messages.document("Msg123")).thenReturn(message);
        when(message.update("voiceExpired", true))
                .thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)))
                .thenReturn(ApiFutures.immediateFailedFuture(new RuntimeException("no doc")));
        var service = new FirestoreService(firestore);

        service.markVoiceExpired("conv_1", "Msg123");
        service.markVoiceExpired("conv_1", "Msg123");
        new FirestoreService(null).markVoiceExpired("conv_1", "Msg123");

        verify(message, org.mockito.Mockito.times(2)).update("voiceExpired", true);
    }

    // ── Purge des messages 3 jours après la livraison ───────────────────────────

    @Test
    void purgeMessages_isANoOpSuccess_whenFirestoreIsNull() {
        assertThat(new FirestoreService(null).purgeMessages("conv_test")).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void purgeMessages_deletesMessagesRecursively_keepsTheDocument_andClearsUnread() throws Exception {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference convRef = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_x")).thenReturn(convRef);
        when(convRef.collection("messages")).thenReturn(messages);
        when(firestore.recursiveDelete(messages)).thenReturn(ApiFutures.immediateFuture(null));
        com.google.cloud.firestore.DocumentSnapshot snap = mock(com.google.cloud.firestore.DocumentSnapshot.class);
        when(snap.exists()).thenReturn(true);
        when(snap.get("senderId")).thenReturn("uid-sender");
        when(snap.get("travelerId")).thenReturn("uid-traveler");
        when(snap.get("revokedRecipientId")).thenReturn(null);
        when(convRef.get()).thenReturn(ApiFutures.immediateFuture(snap));
        when(convRef.update(anyMap())).thenReturn(ApiFutures.immediateFuture(mock(WriteResult.class)));
        CollectionReference userMeta = mock(CollectionReference.class);
        when(firestore.collection("userMeta")).thenReturn(userMeta);
        when(userMeta.document(org.mockito.ArgumentMatchers.anyString())).thenReturn(mock(DocumentReference.class));
        when(firestore.runTransaction(org.mockito.ArgumentMatchers.any(com.google.cloud.firestore.Transaction.Function.class)))
                .thenReturn(ApiFutures.immediateFuture(null));

        assertThat(new FirestoreService(firestore).purgeMessages("conv_x")).isTrue();

        verify(firestore).recursiveDelete(messages);
        verify(convRef, org.mockito.Mockito.never()).delete();
        ArgumentCaptor<Map<String, Object>> update = ArgumentCaptor.forClass(Map.class);
        verify(convRef).update(update.capture());
        assertThat(update.getValue()).containsKey("messagesPurgedAt").containsEntry("lastMessagePreview", null);
        verify(userMeta).document("uid-sender");
        verify(userMeta).document("uid-traveler");
        verify(firestore, org.mockito.Mockito.times(2))
                .runTransaction(org.mockito.ArgumentMatchers.any(com.google.cloud.firestore.Transaction.Function.class));
    }

    @Test
    void purgeMessages_returnsFalse_whenTheDeletionFails() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference convRef = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_x")).thenReturn(convRef);
        when(convRef.collection("messages")).thenReturn(messages);
        when(firestore.recursiveDelete(messages))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("unavailable")));

        assertThat(new FirestoreService(firestore).purgeMessages("conv_x")).isFalse();
        verify(convRef, org.mockito.Mockito.never()).update(anyMap());
    }

    @Test
    void purgeMessages_skipsTheUpdate_whenTheDocumentIsMissing() {
        Firestore firestore = mock(Firestore.class);
        CollectionReference conversations = mock(CollectionReference.class);
        DocumentReference convRef = mock(DocumentReference.class);
        CollectionReference messages = mock(CollectionReference.class);
        when(firestore.collection("conversations")).thenReturn(conversations);
        when(conversations.document("conv_x")).thenReturn(convRef);
        when(convRef.collection("messages")).thenReturn(messages);
        when(firestore.recursiveDelete(messages)).thenReturn(ApiFutures.immediateFuture(null));
        com.google.cloud.firestore.DocumentSnapshot snap = mock(com.google.cloud.firestore.DocumentSnapshot.class);
        when(snap.exists()).thenReturn(false);
        when(convRef.get()).thenReturn(ApiFutures.immediateFuture(snap));

        assertThat(new FirestoreService(firestore).purgeMessages("conv_x")).isTrue();
        verify(convRef, org.mockito.Mockito.never()).update(anyMap());
    }

    // ── unreadCount : relance des messages retenus ───────────────────────────

    private static FirestoreService withUserMeta(ApiFuture<com.google.cloud.firestore.DocumentSnapshot> future) {
        Firestore firestore = mock(Firestore.class);
        CollectionReference userMeta = mock(CollectionReference.class);
        DocumentReference doc = mock(DocumentReference.class);
        when(firestore.collection("userMeta")).thenReturn(userMeta);
        when(userMeta.document("uid-traveler")).thenReturn(doc);
        when(doc.get()).thenReturn(future);
        return new FirestoreService(firestore);
    }

    @Test
    void unreadCount_readsTheConversationCounter() {
        var snap = mock(com.google.cloud.firestore.DocumentSnapshot.class);
        when(snap.get("unread_conv_1")).thenReturn(3L);

        assertThat(withUserMeta(ApiFutures.immediateFuture(snap)).unreadCount("uid-traveler", "conv_1")).hasValue(3);
    }

    @Test
    void unreadCount_isZero_whenTheCounterIsMissing() {
        var snap = mock(com.google.cloud.firestore.DocumentSnapshot.class);

        assertThat(withUserMeta(ApiFutures.immediateFuture(snap)).unreadCount("uid-traveler", "conv_1")).hasValue(0);
    }

    /** « Illisible » n'est pas « lu » : l'appelant doit pouvoir faire la différence. */
    @Test
    void unreadCount_isEmpty_whenFirestoreIsNullOrFails() {
        assertThat(new FirestoreService(null).unreadCount("uid-traveler", "conv_1")).isEmpty();
        assertThat(withUserMeta(ApiFutures.immediateFailedFuture(new RuntimeException("boom")))
                .unreadCount("uid-traveler", "conv_1")).isEmpty();
    }
}
