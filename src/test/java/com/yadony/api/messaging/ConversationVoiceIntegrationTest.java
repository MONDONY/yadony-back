package com.yadony.api.messaging;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Messages vocaux de bout en bout (YADO-2249) : envoi 201/400/401/403/422/429, lecture 200 +
 * Cache-Control / 403 / 404 / 410, conversation destinataire ouverte à un compte sans rôle
 * SENDER/TRAVELER. R2 et Firestore sont simulés : StorageService est espionné (validation réelle
 * du fichier, stockage et lecture simulés), FirestoreService est un mock.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConversationVoiceIntegrationTest {

    static final byte[] M4A = {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' ', 9, 8, 7, 6};

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired ConversationRepository conversationRepository;
    @Autowired MessagingVoiceRepository voiceRepository;
    @MockitoSpyBean StorageService storageService;
    @MockitoBean FirestoreService firestoreService;

    UserEntity sender;
    UserEntity traveler;
    BidEntity bid;
    ConversationEntity conversation;

    @BeforeEach
    void seed() {
        sender = persistUser("Awa", true);
        traveler = persistUser("Moussa", true);
        bid = persistBid(BidStatus.ACCEPTED, PaymentMethod.STRIPE);
        conversation = conversationRepository.saveAndFlush(
                new ConversationEntity(bid.getId(), sender.getId(), traveler.getId(), "conv_voice_" + bid.getId()));
        doAnswer(inv -> inv.getArgument(0) + inv.getArgument(1).toString() + "_voice.m4a")
                .when(storageService).storeMessagingVoice(anyString(), anyString(), any(), any());
    }

    private MockMultipartHttpServletRequestBuilder upload(UUID conversationId, byte[] bytes, String contentType,
                                                          String durationMs) {
        MockMultipartHttpServletRequestBuilder req = multipart("/conversations/{id}/voice", conversationId)
                .file(new MockMultipartFile("file", "voice.m4a", contentType, bytes));
        return durationMs == null ? req : (MockMultipartHttpServletRequestBuilder) req.param("durationMs", durationMs);
    }

    @Test
    void send_returns201_tracesTheVoice_andWritesTheFirestoreMessage() throws Exception {
        String body = mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "12000").param("replyToId", "Prev1")
                        .with(authentication(as(sender))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.messageId").isString())
                .andReturn().getResponse().getContentAsString();
        String messageId = body.replaceAll(".*\"messageId\":\"([A-Za-z0-9]+)\".*", "$1");

        MessagingVoiceEntity row = voiceRepository
                .findByConversationIdAndFirestoreMessageId(conversation.getId(), messageId).orElseThrow();
        assertThat(row.getBidId()).isEqualTo(bid.getId());
        assertThat(row.getDurationMs()).isEqualTo(12_000);
        assertThat(row.getSizeBytes()).isEqualTo(M4A.length);
        verify(firestoreService).addVoiceMessage(eq(conversation.getFirestoreConversationId()), eq(messageId),
                eq(sender.getFirebaseUid()), eq(row.getVoiceKey()), eq(12_000),
                eq("http://localhost:8080/api/v1/conversations/" + conversation.getId() + "/messages/" + messageId + "/voice"),
                eq("Prev1"));
        verify(firestoreService).updateLastMessage(eq(conversation.getFirestoreConversationId()),
                eq(FirestoreService.VOICE_PREVIEW), anyString());
    }

    @Test
    void send_withoutAuthentication_returns401or403() throws Exception {
        int code = mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000"))
                .andReturn().getResponse().getStatus();
        assertThat(code).isIn(401, 403);
        verify(firestoreService, never()).addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void send_andRead_byAnAccountUnknownToTheDatabase_return401() throws Exception {
        UserEntity ghost = new UserEntity();
        ghost.setFirebaseUid("uid-voice-ghost-" + UUID.randomUUID());

        mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000").with(authentication(as(ghost))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("user-not-found"));
        mockMvc.perform(get("/conversations/{id}/messages/{m}/voice", conversation.getId(), "Any1")
                        .with(authentication(as(ghost))))
                .andExpect(status().isUnauthorized());
        verify(firestoreService, never()).addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void send_awaitingMobileMoneyPayment_returns403MediaNotAllowed() throws Exception {
        bid.setStatus(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentMethod(PaymentMethod.MOBILE_MONEY);
        bidRepository.saveAndFlush(bid);

        mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000").with(authentication(as(sender))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("media-not-allowed"));
        verify(firestoreService, never()).addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void send_byAStranger_returns403() throws Exception {
        UserEntity stranger = persistUser("Tiers", true);
        mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000").with(authentication(as(stranger))))
                .andExpect(status().isForbidden());
    }

    @Test
    void send_notAnM4a_returns422InvalidVoice() throws Exception {
        mockMvc.perform(upload(conversation.getId(), "%PDF-1.7 hello world".getBytes(StandardCharsets.UTF_8),
                        "audio/mp4", "5000").with(authentication(as(sender))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-voice"));
        mockMvc.perform(upload(conversation.getId(), M4A, "application/pdf", "5000").with(authentication(as(sender))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-voice"));
    }

    @Test
    void send_durationOutsideOneToSixtySeconds_returns422_andMissingDurationReturns400() throws Exception {
        for (String bad : new String[]{"999", "60001", "0", "-1"}) {
            mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", bad).with(authentication(as(sender))))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("invalid-voice-duration"));
        }
        mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", null).with(authentication(as(sender))))
                .andExpect(status().isBadRequest());
        verify(firestoreService, never()).addVoiceMessage(any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void send_invalidReplyTo_returns422() throws Exception {
        mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000").param("replyToId", "../x")
                        .with(authentication(as(sender))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-reply-to"));
    }

    @Test
    void send_eleventhVoiceInTenMinutes_returns429() throws Exception {
        for (int i = 0; i < ConversationVoiceService.USER_LIMIT; i++) {
            mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000").with(authentication(as(traveler))))
                    .andExpect(status().isCreated());
        }
        mockMvc.perform(upload(conversation.getId(), M4A, "audio/mp4", "5000").with(authentication(as(traveler))))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("media-rate-limited"));
    }

    @Test
    void recipientConversation_isOpenToARoleLessRecipient() throws Exception {
        UserEntity recipient = persistUser("Fatou", false);
        ConversationEntity rc = conversationRepository.saveAndFlush(ConversationEntity.forRecipient(
                bid.getId(), recipient.getId(), traveler.getId(), "conv_voice_r_" + bid.getId()));

        mockMvc.perform(upload(rc.getId(), M4A, "audio/mp4", "5000").with(authentication(asRoleLess(recipient))))
                .andExpect(status().isCreated());
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    private MessagingVoiceEntity seedVoice(String messageId) {
        return voiceRepository.saveAndFlush(new MessagingVoiceEntity(conversation.getId(), bid.getId(), messageId,
                sender.getId(), "messaging/x/" + messageId + "_voice.m4a", 9_000, M4A.length));
    }

    @Test
    void read_returnsBytes_asAudioMp4_withImmutablePrivateCache() throws Exception {
        seedVoice("ReadMe1");
        doReturn(Optional.of(M4A)).when(storageService).downloadBytes("messaging/x/ReadMe1_voice.m4a");
        when(firestoreService.findMessage(any(), eq("ReadMe1")))
                .thenReturn(Optional.of(new FirestoreService.MessageSnapshot("uid", false)));

        mockMvc.perform(get("/conversations/{id}/messages/{m}/voice", conversation.getId(), "ReadMe1")
                        .with(authentication(as(traveler))))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "audio/mp4"))
                .andExpect(header().string("Cache-Control", "max-age=31536000, private, immutable"))
                .andExpect(content().bytes(M4A));
    }

    @Test
    void read_purgedOrDeleted_returns410_unknown404_stranger403() throws Exception {
        MessagingVoiceEntity purged = seedVoice("Purged1");
        purged.markPurged(LocalDateTime.now());
        voiceRepository.saveAndFlush(purged);
        seedVoice("Deleted1");
        when(firestoreService.findMessage(any(), eq("Deleted1")))
                .thenReturn(Optional.of(new FirestoreService.MessageSnapshot("uid", true)));

        mockMvc.perform(get("/conversations/{id}/messages/{m}/voice", conversation.getId(), "Purged1")
                        .with(authentication(as(sender))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("voice-unavailable"));
        mockMvc.perform(get("/conversations/{id}/messages/{m}/voice", conversation.getId(), "Deleted1")
                        .with(authentication(as(sender))))
                .andExpect(status().isGone());
        mockMvc.perform(get("/conversations/{id}/messages/{m}/voice", conversation.getId(), "Unknown1")
                        .with(authentication(as(sender))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("voice-not-found"));
        UserEntity stranger = persistUser("Tiers", true);
        mockMvc.perform(get("/conversations/{id}/messages/{m}/voice", conversation.getId(), "Purged1")
                        .with(authentication(as(stranger))))
                .andExpect(status().isForbidden());
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static UsernamePasswordAuthenticationToken as(UserEntity user) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER")));
    }

    private static UsernamePasswordAuthenticationToken asRoleLess(UserEntity user) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null, List.<GrantedAuthority>of());
    }

    private UserEntity persistUser(String firstName, boolean withRoles) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-voice-" + UUID.randomUUID());
        u.setFirstName(firstName);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.PENDING);
        Set<Role> roles = new HashSet<>();
        if (withRoles) {
            roles.add(Role.SENDER);
            roles.add(Role.TRAVELER);
        }
        u.setRoles(roles);
        u.setTotalTrips(0);
        return userRepository.save(u);
    }

    private BidEntity persistBid(BidStatus status, PaymentMethod method) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        a = announcementRepository.save(a);

        BidEntity b = new BidEntity();
        b.setAnnouncementId(a.getId());
        b.setSenderId(sender.getId());
        b.setWeightKg(new BigDecimal("3.00"));
        b.setStatus(status);
        b.setPaymentMethod(method);
        b.setRecipientName("Fatou Diop");
        b.setRecipientPhone("+221 77 123 45 67");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        b.setTrackingNumber("DON-" + suffix);
        b.setTrackingToken(UUID.randomUUID().toString());
        b.setConfirmationCode("123456");
        return bidRepository.saveAndFlush(b);
    }
}
