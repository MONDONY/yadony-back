package com.yadony.api.messaging;

import com.github.benmanes.caffeine.cache.Cache;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ConversationVoiceService — envoi et lecture des messages vocaux (YADO-2249)")
class ConversationVoiceServiceTest {

    ConversationRepository conversationRepository = mock(ConversationRepository.class);
    ConversationService conversationService = mock(ConversationService.class);
    ConversationMediaPolicy policy = mock(ConversationMediaPolicy.class);
    MessagingVoiceRepository voiceRepository = mock(MessagingVoiceRepository.class);
    StorageService storageService = mock(StorageService.class);
    FirestoreService firestoreService = mock(FirestoreService.class);
    AuditService auditService = mock(AuditService.class);
    Cache<String, AtomicInteger> userCache = new MessagingMediaConfig().messagingVoiceUserRateCache();
    Cache<String, AtomicInteger> convCache = new MessagingMediaConfig().messagingVoiceConversationRateCache();
    ConversationVoiceService service;

    UserEntity sender;
    ConversationEntity conv;
    UUID bidId = UUID.randomUUID();
    byte[] audio = {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' ', 1, 2, 3};
    MockMultipartFile file = new MockMultipartFile("file", "voice.m4a", "audio/mp4", audio);

    @BeforeEach
    void setUp() throws Exception {
        service = new ConversationVoiceService(conversationRepository, conversationService, policy, voiceRepository,
                storageService, firestoreService, auditService, userCache, convCache, "https://api.yadony.test/");
        sender = ConversationMediaPolicyTest.user(UUID.randomUUID());
        conv = ConversationMediaPolicyTest.withId(
                new ConversationEntity(bidId, sender.getId(), UUID.randomUUID(), "conv_" + bidId));
        when(conversationRepository.findByIdAndParticipant(conv.getId(), sender.getId())).thenReturn(Optional.of(conv));
        when(conversationRepository.findByIdAndParticipantIgnoreDeleted(conv.getId(), sender.getId()))
                .thenReturn(Optional.of(conv));
        when(storageService.storeMessagingVoice(anyString(), anyString(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(0) + inv.getArgument(1).toString() + "_voice.m4a");
        when(voiceRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void sendVoice_storesTracesWritesFirestore_andUpdatesPreview() {
        String messageId = service.sendVoice(conv.getId(), sender, file, 12_000, "  Reply42 ");

        assertThat(messageId).matches("[A-Za-z0-9]{20}");
        String key = "messaging/" + conv.getFirestoreConversationId() + "/" + messageId + "_voice.m4a";
        verify(storageService).validateVoiceUpload(file);
        verify(storageService).storeMessagingVoice(eq("messaging/" + conv.getFirestoreConversationId() + "/"),
                eq(messageId), eq(audio), eq(sender.getId()));

        ArgumentCaptor<MessagingVoiceEntity> row = ArgumentCaptor.forClass(MessagingVoiceEntity.class);
        verify(voiceRepository).save(row.capture());
        assertThat(row.getValue().getConversationId()).isEqualTo(conv.getId());
        assertThat(row.getValue().getBidId()).isEqualTo(bidId);
        assertThat(row.getValue().getFirestoreMessageId()).isEqualTo(messageId);
        assertThat(row.getValue().getSenderId()).isEqualTo(sender.getId());
        assertThat(row.getValue().getVoiceKey()).isEqualTo(key);
        assertThat(row.getValue().getDurationMs()).isEqualTo(12_000);
        assertThat(row.getValue().getSizeBytes()).isEqualTo(audio.length);

        verify(firestoreService).addVoiceMessage(conv.getFirestoreConversationId(), messageId,
                sender.getFirebaseUid(), key, 12_000,
                "https://api.yadony.test/api/v1/conversations/" + conv.getId() + "/messages/" + messageId + "/voice",
                "Reply42");
        verify(conversationService).updateLastMessage(conv.getFirestoreConversationId(), FirestoreService.VOICE_PREVIEW);
        verify(auditService).log(eq("conversation"), eq(conv.getId()), eq("MESSAGE_VOICE_SENT"), eq(sender.getId()), any());
    }

    @Test
    void sendVoice_acceptsTheDurationBounds_oneSecondAndOneMinute() {
        service.sendVoice(conv.getId(), sender, file, 1_000, null);
        service.sendVoice(conv.getId(), sender, file, 60_000, null);
        verify(voiceRepository, org.mockito.Mockito.times(2)).save(any());
    }

    @Test
    void sendVoice_checksParticipantBlockAndPolicy_beforeTouchingTheFile() {
        when(conversationRepository.findByIdAndParticipant(conv.getId(), sender.getId())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        when(conversationRepository.findByIdAndParticipant(conv.getId(), sender.getId())).thenReturn(Optional.of(conv));
        doThrow(new YadonyBusinessException(HttpStatus.FORBIDDEN, "media-not-allowed", "t", "d"))
                .when(policy).assertVoiceAllowed(conv, sender);
        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("media-not-allowed"));
        verify(conversationService, org.mockito.Mockito.atLeastOnce()).assertMessagingAllowed(conv, sender.getId());
        verify(storageService, never()).validateVoiceUpload(any());
        verify(firestoreService, never()).addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void sendVoice_rejectsDurationOutsideOneToSixtySeconds_with422() {
        for (int bad : new int[]{0, 999, 60_001, 120_000, -5}) {
            assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, bad, null))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(e.getErrorCode()).isEqualTo("invalid-voice-duration");
                    });
        }
        verify(storageService, never()).storeMessagingVoice(any(), any(), any(), any());
        assertThat(userCache.getIfPresent(sender.getId().toString())).isNull();
    }

    @Test
    void sendVoice_rejectsInvalidFile_withoutConsumingQuota() {
        doThrow(new YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-voice", "t", "d"))
                .when(storageService).validateVoiceUpload(file);

        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("invalid-voice"));
        verify(storageService, never()).storeMessagingVoice(any(), any(), any(), any());
        assertThat(userCache.getIfPresent(sender.getId().toString())).isNull();
    }

    @Test
    void sendVoice_rejectsInvalidReplyTo_with422_andBlankMeansNoQuote() {
        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, "bad id!"))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("invalid-reply-to");
                });
        service.sendVoice(conv.getId(), sender, file, 5_000, "   ");
        verify(firestoreService).addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), isNull());
    }

    @Test
    void sendVoice_limitsTenPerUser_thenReturns429_andARefusalConsumesNothing() {
        for (int i = 0; i < ConversationVoiceService.USER_LIMIT; i++) {
            service.sendVoice(conv.getId(), sender, file, 5_000, null);
        }
        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(e.getErrorCode()).isEqualTo("media-rate-limited");
                });
        assertThat(userCache.getIfPresent(sender.getId().toString()).get())
                .isEqualTo(ConversationVoiceService.USER_LIMIT);
    }

    @Test
    void sendVoice_limitsFiftyPerConversationPerDay() {
        convCache.put(conv.getId() + ":" + sender.getId(),
                new AtomicInteger(ConversationVoiceService.CONVERSATION_DAILY_LIMIT));
        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThat(userCache.getIfPresent(sender.getId().toString()).get()).isZero();
    }

    @Test
    void sendVoice_firestoreFailure_cleansUp_andReturns503() {
        doThrow(new RuntimeException("firestore down")).when(firestoreService)
                .addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), any());

        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(e.getErrorCode()).isEqualTo("media-send-failed");
                });

        ArgumentCaptor<MessagingVoiceEntity> row = ArgumentCaptor.forClass(MessagingVoiceEntity.class);
        verify(voiceRepository, org.mockito.Mockito.times(2)).save(row.capture());
        // Message jamais écrit : la ligne ne désigne rien (soft delete, jamais de DELETE).
        assertThat(row.getAllValues().get(1).getDeletedAt()).isNotNull();
        verify(storageService).deleteQuietly(startsWith("messaging/" + conv.getFirestoreConversationId() + "/"));
        verify(conversationService, never()).updateLastMessage(any(), any());
        assertThat(userCache.getIfPresent(sender.getId().toString()).get()).isZero();
        assertThat(convCache.getIfPresent(conv.getId() + ":" + sender.getId()).get()).isZero();
    }

    @Test
    void sendVoice_r2Failure_returns503_andGivesTheQuotaBack() {
        when(storageService.storeMessagingVoice(anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("r2 down"));

        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verify(voiceRepository, never()).save(any());
        verify(storageService, never()).deleteQuietly(any());
        assertThat(userCache.getIfPresent(sender.getId().toString()).get()).isZero();
    }

    @Test
    void sendVoice_storageBusinessError_isRethrownAsIs_andGivesTheQuotaBack() {
        when(storageService.storeMessagingVoice(anyString(), anyString(), any(), any()))
                .thenThrow(new YadonyBusinessException(HttpStatus.TOO_MANY_REQUESTS, "photo-upload-quota-exceeded", "t", "d"));

        assertThatThrownBy(() -> service.sendVoice(conv.getId(), sender, file, 5_000, null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("photo-upload-quota-exceeded"));
        assertThat(userCache.getIfPresent(sender.getId().toString()).get()).isZero();
    }

    // ── lecture ─────────────────────────────────────────────────────────────

    private MessagingVoiceEntity voiceRow(String messageId) {
        return new MessagingVoiceEntity(conv.getId(), bidId, messageId, sender.getId(),
                "messaging/x/" + messageId + "_voice.m4a", 9_000, audio.length);
    }

    @Test
    void loadVoice_returnsTheBytes_toAParticipant() {
        when(voiceRepository.findByConversationIdAndFirestoreMessageId(conv.getId(), "Msg1"))
                .thenReturn(Optional.of(voiceRow("Msg1")));
        when(firestoreService.findMessage(conv.getFirestoreConversationId(), "Msg1"))
                .thenReturn(Optional.of(new FirestoreService.MessageSnapshot("uid", false)));
        when(storageService.downloadBytes("messaging/x/Msg1_voice.m4a")).thenReturn(Optional.of(audio));

        assertThat(service.loadVoice(conv.getId(), sender.getId(), "Msg1")).isEqualTo(audio);
    }

    @Test
    void loadVoice_nonParticipant_is403_invalidId_is404_unknownRow_is404() {
        assertThatThrownBy(() -> service.loadVoice(conv.getId(), UUID.randomUUID(), "Msg1"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        for (String bad : new String[]{null, "bad id!", "a".repeat(41)}) {
            assertThatThrownBy(() -> service.loadVoice(conv.getId(), sender.getId(), bad))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                        assertThat(e.getErrorCode()).isEqualTo("voice-not-found");
                    });
        }
        when(voiceRepository.findByConversationIdAndFirestoreMessageId(conv.getId(), "Nope"))
                .thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.loadVoice(conv.getId(), sender.getId(), "Nope"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("voice-not-found"));
    }

    @Test
    void loadVoice_purgedOrModeratedOrMissingObject_is410() {
        MessagingVoiceEntity purged = voiceRow("Purged1");
        purged.markPurged(java.time.LocalDateTime.now());
        when(voiceRepository.findByConversationIdAndFirestoreMessageId(conv.getId(), "Purged1"))
                .thenReturn(Optional.of(purged));
        assertGone("Purged1");

        when(voiceRepository.findByConversationIdAndFirestoreMessageId(conv.getId(), "Moder1"))
                .thenReturn(Optional.of(voiceRow("Moder1")));
        when(firestoreService.findMessage(conv.getFirestoreConversationId(), "Moder1"))
                .thenReturn(Optional.of(new FirestoreService.MessageSnapshot("uid", true)));
        assertGone("Moder1");

        when(voiceRepository.findByConversationIdAndFirestoreMessageId(conv.getId(), "Lost1"))
                .thenReturn(Optional.of(voiceRow("Lost1")));
        when(firestoreService.findMessage(conv.getFirestoreConversationId(), "Lost1"))
                .thenReturn(Optional.empty());
        when(storageService.downloadBytes("messaging/x/Lost1_voice.m4a")).thenReturn(Optional.empty());
        assertGone("Lost1");
    }

    private void assertGone(String messageId) {
        assertThatThrownBy(() -> service.loadVoice(conv.getId(), sender.getId(), messageId))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE);
                    assertThat(e.getErrorCode()).isEqualTo("voice-unavailable");
                });
    }

    private static String startsWith(String prefix) {
        return org.mockito.ArgumentMatchers.startsWith(prefix);
    }
}
