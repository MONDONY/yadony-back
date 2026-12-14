package com.yadony.api.messaging;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.MessagingMediaRetentionHold;
import com.yadony.api.common.StorageService;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MessagingImageRetentionService — conservation des photos (FLUTTER-B4)")
class MessagingImageRetentionServiceTest {

    static final Instant NOW = Instant.parse("2026-10-07T12:00:00Z");
    static final LocalDateTime NOW_LDT = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

    MessagingImageRepository imageRepository = mock(MessagingImageRepository.class);
    MessagingVoiceRepository voiceRepository = mock(MessagingVoiceRepository.class);
    ConversationRepository conversationRepository = mock(ConversationRepository.class);
    BidRepository bidRepository = mock(BidRepository.class);
    StorageService storageService = mock(StorageService.class);
    FirestoreService firestoreService = mock(FirestoreService.class);
    AuditService auditService = mock(AuditService.class);
    MessagingMediaRetentionHold disputeHold = mock(MessagingMediaRetentionHold.class);
    MessagingMediaRetentionHold reportHold = mock(MessagingMediaRetentionHold.class);
    PlatformSettingsService settings = mock(PlatformSettingsService.class);
    MessagingImageRetentionService service;

    UUID bidId = UUID.randomUUID();
    ConversationEntity conv;
    MessagingImageEntity img;

    @BeforeEach
    void setUp() throws Exception {
        service = new MessagingImageRetentionService(imageRepository, voiceRepository, conversationRepository, bidRepository,
                storageService, firestoreService, auditService, List.of(disputeHold, reportHold), settings,
                Clock.fixed(NOW, ZoneOffset.UTC));
        conv = ConversationMediaPolicyTest.withId(
                new ConversationEntity(bidId, UUID.randomUUID(), UUID.randomUUID(), "conv_" + bidId));
        img = new MessagingImageEntity(conv.getId(), bidId, "Msg1", UUID.randomUUID(),
                "messaging/conv_x/Msg1_full.jpg", "messaging/conv_x/Msg1_thumb.jpg");
        org.mockito.Mockito.lenient().when(settings.photoRetentionDays()).thenReturn(7);
        when(imageRepository.findBidIdsWithLiveImages()).thenReturn(List.of(bidId));
        when(imageRepository.findLiveByBidId(bidId)).thenReturn(List.of(img));
        when(conversationRepository.findAllByBidId(bidId)).thenReturn(List.of(conv));
        when(conversationRepository.findAllById(any())).thenReturn(List.of(conv));
    }

    static BidEntity bid(BidStatus status, LocalDateTime updatedAt, LocalDateTime deliveredAt) throws Exception {
        BidEntity b = new BidEntity();
        b.setStatus(status);
        Field f = com.yadony.api.common.BaseEntity.class.getDeclaredField("updatedAt");
        f.setAccessible(true);
        f.set(b, updatedAt);
        if (deliveredAt != null) b.markDelivered(deliveredAt);
        return b;
    }

    @ParameterizedTest(name = "{0} : jamais purgé par l'échéance")
    @EnumSource(value = BidStatus.class, names = {"AWAITING_PAYMENT", "PENDING", "PAYMENT_ESCROWED", "NEGOTIATING",
            "ACCEPTED", "HANDED_OVER", "IN_TRANSIT", "ARRIVED"})
    void runningBid_hasNoRetentionEnd(BidStatus status) throws Exception {
        assertThat(MessagingImageRetentionService.retentionEnd(bid(status, NOW_LDT.minusYears(1), null), 7)).isEmpty();
    }

    @Test
    void retentionEnd_isDeliveryPlus7_orEndOfBidPlus7() throws Exception {
        assertThat(MessagingImageRetentionService.retentionEnd(
                bid(BidStatus.COMPLETED, NOW_LDT, NOW_LDT.minusDays(2)), 7)).contains(NOW_LDT.plusDays(5));
        // Livré sans date : repli sur la dernière mise à jour.
        assertThat(MessagingImageRetentionService.retentionEnd(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(1), null), 7)).contains(NOW_LDT.plusDays(6));
        for (BidStatus s : List.of(BidStatus.CANCELLED, BidStatus.NO_SHOW, BidStatus.PARCEL_REFUSED,
                BidStatus.REJECTED, BidStatus.EXPIRED, BidStatus.NEGOTIATION_CLOSED)) {
            assertThat(MessagingImageRetentionService.retentionEnd(bid(s, NOW_LDT.minusDays(3), null), 7))
                    .contains(NOW_LDT.plusDays(4));
        }
        assertThat(MessagingImageRetentionService.retentionEnd(bid(null, NOW_LDT, null), 7)).isEmpty();
        assertThat(MessagingImageRetentionService.retentionEnd(bid(BidStatus.CANCELLED, null, null), 7)).isEmpty();
    }

    @Test
    void purgeExpired_deletesObjects_marksRow_flagsFirestore_andAudits() throws Exception {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(8), NOW_LDT.minusDays(7))));

        assertThat(service.purgeExpired()).isEqualTo(1);

        verify(storageService).deleteFile("messaging/conv_x/Msg1_full.jpg");
        verify(storageService).deleteFile("messaging/conv_x/Msg1_thumb.jpg");
        assertThat(img.getPurgedAt()).isEqualTo(NOW_LDT);
        verify(imageRepository).save(img);
        verify(firestoreService).markImageExpired(conv.getFirestoreConversationId(), "Msg1");
        verify(auditService).log(eq("bid"), eq(bidId), eq("MESSAGING_IMAGES_PURGED"), eq(null), any());
    }

    @Test
    void purgeExpired_keepsPhotos_beforeTheDeadline() throws Exception {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT, NOW_LDT.minusDays(6))));
        assertThat(service.purgeExpired()).isZero();
        verify(storageService, never()).deleteFile(anyString());
    }

    @Test
    void purgeExpired_keepsPhotos_whenSettingRaisesRetentionTo30Days() throws Exception {
        when(settings.photoRetentionDays()).thenReturn(30);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(10), NOW_LDT.minusDays(10))));
        assertThat(service.purgeExpired()).isZero();
        verify(storageService, never()).deleteFile(anyString());
    }

    @Test
    void purgeExpired_keepsPhotos_ofARunningBid() throws Exception {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid(BidStatus.IN_TRANSIT, NOW_LDT.minusDays(60), null)));
        assertThat(service.purgeExpired()).isZero();
        verify(imageRepository, never()).findLiveByBidId(any());
    }

    @Test
    void purgeExpired_keepsPhotos_whileADisputeOrReportIsOpen() throws Exception {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.CANCELLED, NOW_LDT.minusDays(30), null)));
        when(disputeHold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(service.purgeExpired()).isZero();

        when(disputeHold.holds(eq(bidId), any())).thenReturn(false);
        when(reportHold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(service.purgeExpired()).isZero();
        verify(storageService, never()).deleteFile(anyString());

        // Procédure close : la purge passe.
        when(reportHold.holds(eq(bidId), any())).thenReturn(false);
        assertThat(service.purgeExpired()).isEqualTo(1);
    }

    @Test
    void purgeExpired_purgesPhotos_ofAVanishedBid() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        assertThat(service.purgeExpired()).isEqualTo(1);
    }

    @Test
    void purgeExpired_leavesRowIntact_whenR2Fails_soTheNextRunRetries() throws Exception {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(30), NOW_LDT.minusDays(30))));
        doThrow(new RuntimeException("R2 down")).when(storageService).deleteFile(anyString());
        assertThat(service.purgeExpired()).isZero();
        assertThat(img.isPurged()).isFalse();
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    void purgeExpired_skipsPhotosWithoutConversation_forFirestoreOnly() throws Exception {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(30), NOW_LDT.minusDays(30))));
        when(conversationRepository.findAllById(any())).thenReturn(List.of());
        assertThat(service.purgeExpired()).isEqualTo(1);
        verify(firestoreService, never()).markImageExpired(any(), any());
    }

    @Test
    void purgeExpired_survivesAFailingBid() {
        when(bidRepository.findById(bidId)).thenThrow(new RuntimeException("db"));
        assertThat(service.purgeExpired()).isZero();
    }

    @Test
    void purgeBidIfDue_noLiveImages_isNoop() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        when(imageRepository.findLiveByBidId(bidId)).thenReturn(List.of());
        assertThat(service.purgeBidIfDue(bidId)).isZero();
    }

    // ── Les deux parties ont supprimé la conversation ──────────────────────────

    @Test
    void purgeConversation_deletesPrefix_andMarksRows() {
        MessagingImageEntity already = new MessagingImageEntity(conv.getId(), bidId, "Old", UUID.randomUUID(), "a", "b");
        already.markPurged(NOW_LDT.minusDays(1));
        when(imageRepository.findByConversationId(conv.getId())).thenReturn(List.of(img, already));

        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isTrue();

        verify(storageService).deleteByPrefix("messaging/" + conv.getFirestoreConversationId() + "/");
        assertThat(img.getPurgedAt()).isEqualTo(NOW_LDT);
        assertThat(already.getPurgedAt()).isEqualTo(NOW_LDT.minusDays(1));
        verify(auditService).log(eq("conversation"), eq(conv.getId()), eq("MESSAGING_IMAGES_PURGED"),
                eq(conv.getTravelerId()), any());
    }

    @Test
    void purgeConversation_isHeld_byAnOpenProcedure() {
        when(reportHold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isFalse();
        verify(storageService, never()).deleteByPrefix(anyString());
    }

    @Test
    void purgeConversation_returnsFalse_whenR2Fails() {
        doThrow(new RuntimeException("R2 down")).when(storageService).deleteByPrefix(anyString());
        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isFalse();
        verify(imageRepository, never()).save(any());
    }

    @Test
    void purgeConversation_withoutPhotos_doesNotAudit() {
        when(imageRepository.findByConversationId(conv.getId())).thenReturn(List.of());
        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isTrue();
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    // ── Messages vocaux (YADO-2249) : mêmes règles que les photos ───────────────

    MessagingVoiceEntity voiceRow(String messageId) {
        return new MessagingVoiceEntity(conv.getId(), bidId, messageId, UUID.randomUUID(),
                "messaging/conv_x/" + messageId + "_voice.m4a", 9_000, 5_000);
    }

    void onlyVoices(MessagingVoiceEntity... voices) {
        when(imageRepository.findBidIdsWithLiveImages()).thenReturn(List.of());
        when(imageRepository.findLiveByBidId(bidId)).thenReturn(List.of());
        when(voiceRepository.findBidIdsWithLiveVoices()).thenReturn(List.of(bidId));
        when(voiceRepository.findLiveByBidId(bidId)).thenReturn(List.of(voices));
    }

    @Test
    void purgeExpired_purgesAVoice_deletesTheObject_marksRow_flagsFirestore_andAudits() throws Exception {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        onlyVoices(voice);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(8), NOW_LDT.minusDays(7))));

        assertThat(service.purgeExpired()).isEqualTo(1);

        verify(storageService).deleteFile("messaging/conv_x/Voice1_voice.m4a");
        assertThat(voice.getPurgedAt()).isEqualTo(NOW_LDT);
        verify(voiceRepository).save(voice);
        verify(firestoreService).markVoiceExpired(conv.getFirestoreConversationId(), "Voice1");
        verify(auditService).log(eq("bid"), eq(bidId), eq("MESSAGING_VOICES_PURGED"), eq(null), any());
        verify(auditService, never()).log(any(), any(), eq("MESSAGING_IMAGES_PURGED"), any(), any());
    }

    @Test
    void purgeExpired_purgesPhotosAndVoicesTogether_andCountsBoth() throws Exception {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        when(voiceRepository.findBidIdsWithLiveVoices()).thenReturn(List.of(bidId));
        when(voiceRepository.findLiveByBidId(bidId)).thenReturn(List.of(voice));
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(8), NOW_LDT.minusDays(7))));

        assertThat(service.purgeExpired()).isEqualTo(2);

        assertThat(img.isPurged()).isTrue();
        assertThat(voice.isPurged()).isTrue();
        verify(auditService).log(eq("bid"), eq(bidId), eq("MESSAGING_IMAGES_PURGED"), eq(null), any());
        verify(auditService).log(eq("bid"), eq(bidId), eq("MESSAGING_VOICES_PURGED"), eq(null), any());
    }

    @Test
    void purgeExpired_keepsVoices_beforeTheDeadline_ofARunningBid_andWhileAProcedureIsOpen() throws Exception {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        onlyVoices(voice);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT, NOW_LDT.minusDays(6))));
        assertThat(service.purgeExpired()).isZero();

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid(BidStatus.IN_TRANSIT, NOW_LDT.minusDays(60), null)));
        assertThat(service.purgeExpired()).isZero();

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.CANCELLED, NOW_LDT.minusDays(30), null)));
        when(disputeHold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(service.purgeExpired()).isZero();

        verify(storageService, never()).deleteFile(anyString());
        assertThat(voice.isPurged()).isFalse();
    }

    @Test
    void purgeExpired_leavesTheVoiceRowIntact_whenR2Fails_soTheNextRunRetries() throws Exception {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        onlyVoices(voice);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(
                bid(BidStatus.COMPLETED, NOW_LDT.minusDays(30), NOW_LDT.minusDays(30))));
        doThrow(new RuntimeException("R2 down")).when(storageService).deleteFile(anyString());

        assertThat(service.purgeExpired()).isZero();

        assertThat(voice.isPurged()).isFalse();
        verify(voiceRepository, never()).save(any());
        verify(firestoreService, never()).markVoiceExpired(any(), any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    void purgeExpired_purgesAVoice_ofAVanishedBid_withoutFirestoreFlagWhenTheConversationIsGone() {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        onlyVoices(voice);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        when(conversationRepository.findAllById(any())).thenReturn(List.of());

        assertThat(service.purgeExpired()).isEqualTo(1);

        assertThat(voice.isPurged()).isTrue();
        verify(firestoreService, never()).markVoiceExpired(any(), any());
    }

    @Test
    void purgeConversation_marksTheVoiceRows_afterTheR2Prefix_andAudits() {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        MessagingVoiceEntity already = voiceRow("Old");
        already.markPurged(NOW_LDT.minusDays(1));
        when(voiceRepository.findByConversationId(conv.getId())).thenReturn(List.of(voice, already));

        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isTrue();

        verify(storageService).deleteByPrefix("messaging/" + conv.getFirestoreConversationId() + "/");
        assertThat(voice.getPurgedAt()).isEqualTo(NOW_LDT);
        assertThat(already.getPurgedAt()).isEqualTo(NOW_LDT.minusDays(1));
        verify(voiceRepository).save(voice);
        verify(auditService).log(eq("conversation"), eq(conv.getId()), eq("MESSAGING_VOICES_PURGED"),
                eq(conv.getTravelerId()), any());
    }

    @Test
    void purgeConversation_withProcedureOrR2Failure_leavesTheVoiceRowsAlone() {
        MessagingVoiceEntity voice = voiceRow("Voice1");
        when(voiceRepository.findByConversationId(conv.getId())).thenReturn(List.of(voice));

        when(reportHold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isFalse();

        when(reportHold.holds(eq(bidId), any())).thenReturn(false);
        doThrow(new RuntimeException("R2 down")).when(storageService).deleteByPrefix(anyString());
        assertThat(service.purgeConversation(conv, conv.getTravelerId())).isFalse();

        assertThat(voice.isPurged()).isFalse();
        verify(voiceRepository, never()).save(any());
    }

    @Test
    void scheduler_delegatesToTheService() {
        MessagingImageRetentionService retention = mock(MessagingImageRetentionService.class);
        new MessagingImagePurgeScheduler(retention).purgeExpiredImages();
        verify(retention).purgeExpired();
    }
}
