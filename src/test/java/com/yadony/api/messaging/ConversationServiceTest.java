package com.yadony.api.messaging;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.LocalizedText;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.messaging.dto.ConversationResponse;
import com.yadony.api.auth.KycStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.yadony.api.messaging.SystemTextMatchers.text;
import static com.yadony.api.messaging.SystemTextMatchers.textContaining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ConversationServiceTest {

    @Mock ConversationRepository conversationRepository;
    @Mock FirestoreService firestoreService;
    @Mock UserRepository userRepository;
    @Mock AuditService auditService;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock StorageService storageService;
    @Mock BlockVisibility blockVisibility;
    @Mock com.yadony.api.common.CallAvailability callAvailability;

    ConversationService service;

    UUID bidId      = UUID.randomUUID();
    UUID senderId   = UUID.randomUUID();
    UUID travelerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        lenient().when(storageService.avatarUrl(any())).thenAnswer(inv -> inv.getArgument(0));
        service = new ConversationService(conversationRepository, firestoreService, userRepository, auditService,
                bidRepository, announcementRepository, storageService, blockVisibility, callAvailability,
                org.mockito.Mockito.mock(ConversationMediaPolicy.class),
                org.mockito.Mockito.mock(MessagingImageRetentionService.class));

        UserEntity sender   = mockUser(senderId,   "Alice", "Martin", "uid-sender");
        UserEntity traveler = mockUser(travelerId, "Bob",   "Dupont", "uid-traveler");
        lenient().when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        lenient().when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
    }

    @Test
    void createConversation_persistsEntityAndCallsFirestore() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        ConversationEntity saved = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.save(any())).thenReturn(saved);

        ConversationEntity result = service.createConversationForBid(bidId, senderId, travelerId);

        assertThat(result.getBidId()).isEqualTo(bidId);
        verify(firestoreService).createConversation(eq("conv_" + bidId), anyMap());
        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), any());
        verify(auditService).log(eq("conversation"), any(), eq("CONVERSATION_CREATED"), eq(senderId), anyMap());
    }

    @Test
    void createConversation_isIdempotent_whenAlreadyExists() {
        ConversationEntity existing = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(existing));

        service.createConversationForBid(bidId, senderId, travelerId);

        verifyNoInteractions(firestoreService);
        verify(conversationRepository, never()).save(any());
    }

    // ── Conversation ouverte avant l'acceptation (le voyageur pose ses questions) ──

    private void stubNewConversation() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        when(conversationRepository.save(any()))
                .thenReturn(new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId));
    }

    private static final String QUESTIONS_EN = "You can ask your questions before deciding. "
            + "The phone number stays hidden until the request is accepted.";

    /** Expéditeur en anglais, voyageur en français : le cas où une seule langue ne suffit pas. */
    private void senderReadsEnglish() {
        service.setMessagesResolver(new MessagesResolver(TestMessages.source(),
                id -> Optional.of(id.equals(senderId) ? AppLanguage.EN : AppLanguage.FR)));
    }

    @Test
    void createConversation_beforeAcceptance_postsQuestionsMessage() {
        stubNewConversation();
        senderReadsEnglish();

        service.createConversationForBid(bidId, senderId, travelerId, true);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), text(QUESTIONS_EN));
        verify(firestoreService).createConversation(eq("conv_" + bidId),
                argThat(data -> QUESTIONS_EN.equals(data.get("lastMessagePreview"))));
    }

    @Test
    void createConversation_afterAcceptance_keepsConnectionMessage() {
        stubNewConversation();

        service.createConversationForBid(bidId, senderId, travelerId, false);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId),
                text("Connexion établie ! Vous pouvez maintenant échanger pour organiser la remise."));
    }

    /** Un message système est lu par les deux participants : chacun doit pouvoir le lire dans sa langue. */
    @Test
    void createConversation_afterAcceptance_writesTheWelcomeInBothLanguages() {
        stubNewConversation();
        senderReadsEnglish();

        service.createConversationForBid(bidId, senderId, travelerId, false);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), eq(new LocalizedText(
                "You're connected! You can now chat to arrange the handover.",
                Map.of("fr", "Connexion établie ! Vous pouvez maintenant échanger pour organiser la remise.",
                        "en", "You're connected! You can now chat to arrange the handover."))));
        verify(firestoreService).createConversation(eq("conv_" + bidId), argThat(data ->
                "You're connected!".equals(data.get("lastMessagePreview"))
                        && Map.of("fr", "Connexion établie !", "en", "You're connected!")
                                .equals(data.get("lastMessagePreviewByLanguage"))));
    }

    private String previewRead(Map<String, Object> meta, String acceptLanguage) {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        TestMessages.requestWithAcceptLanguage(acceptLanguage);
        try {
            return service.toResponse(conv, travelerId, Map.of(conv.getFirestoreConversationId(), meta))
                    .lastMessagePreview();
        } finally {
            TestMessages.clearRequest();
        }
    }

    @Test
    void lastMessagePreview_ofASystemMessage_isInTheReadersLanguage() {
        Map<String, Object> meta = Map.of("lastMessagePreview", "You're connected!",
                "lastMessagePreviewByLanguage", Map.of("fr", "Connexion établie !", "en", "You're connected!"));

        assertThat(previewRead(meta, "fr")).isEqualTo("Connexion établie !");
        assertThat(previewRead(meta, "en")).isEqualTo("You're connected!");
    }

    /** Un participant a écrit depuis : la table des langues ne décrit plus le dernier message. */
    @Test
    void lastMessagePreview_ofAUserMessage_isLeftAsWritten() {
        Map<String, Object> meta = Map.of("lastMessagePreview", "Hello, is it still available?",
                "lastMessagePreviewByLanguage", Map.of("fr", "Connexion établie !", "en", "You're connected!"));

        assertThat(previewRead(meta, "fr")).isEqualTo("Hello, is it still available?");
    }

    @Test
    void lastMessagePreview_withoutLanguages_isLeftAsWritten() {
        assertThat(previewRead(Map.of("lastMessagePreview", "Connexion établie !"), "en"))
                .isEqualTo("Connexion établie !");
        assertThat(previewRead(Map.of(), "en")).isNull();
        Map<String, Object> incomplete = Map.of("lastMessagePreview", "You're connected!",
                "lastMessagePreviewByLanguage", Map.of("en", "You're connected!"));
        assertThat(previewRead(incomplete, "fr")).isEqualTo("You're connected!");
    }

    @Test
    void createConversation_threeArgs_neverReadsTheBid_soAnAcceptanceRaceCannotChooseTheQuestionsMessage() {
        // L'acceptation publie son événement avant le commit : relire le bid ici pourrait
        // y lire encore PENDING. L'appelant dit lui-même s'il s'agit d'une demande en attente.
        stubNewConversation();

        service.createConversationForBid(bidId, senderId, travelerId);

        verifyNoInteractions(bidRepository);
        verify(firestoreService).addSystemMessage(eq("conv_" + bidId),
                text("Connexion établie ! Vous pouvez maintenant échanger pour organiser la remise."));
    }

    @Test
    void createConversation_beforeAcceptanceWithoutResolver_fallsBackToFrenchText() {
        stubNewConversation();

        service.createConversationForBid(bidId, senderId, travelerId, true);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId),
                textContaining("Vous pouvez poser vos questions"));
    }

    @Test
    void getOrCreateByBidId_acceptedBid_createsTheConversationWithTheConnectionMessage() {
        stubTravelerOpensConversationOfBid(BidStatus.ACCEPTED);

        service.getOrCreateByBidId(bidId, travelerId);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId),
                text("Connexion établie ! Vous pouvez maintenant échanger pour organiser la remise."));
    }

    @Test
    void getOrCreateByBidId_pendingBid_createsTheConversationWithTheQuestionsMessage() {
        stubTravelerOpensConversationOfBid(BidStatus.PENDING);
        senderReadsEnglish();

        service.getOrCreateByBidId(bidId, travelerId);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), text(QUESTIONS_EN));
    }

    @Test
    void getOrCreateByBidId_escrowedBid_createsTheConversationWithTheQuestionsMessage() {
        stubTravelerOpensConversationOfBid(BidStatus.PAYMENT_ESCROWED);
        senderReadsEnglish();

        service.getOrCreateByBidId(bidId, travelerId);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), text(QUESTIONS_EN));
    }

    /** Refonte R3 : une demande d'achat en ligne ouvre sa discussion, quel que soit le moment. */
    @Test
    void getOrCreateByBidId_shoppingRequest_saysWhenVoiceAndCallsOpen() {
        for (BidStatus status : new BidStatus[]{BidStatus.NEGOTIATING, BidStatus.PENDING, BidStatus.ACCEPTED}) {
            org.mockito.Mockito.clearInvocations(firestoreService);
            stubTravelerOpensConversationOfBid(status);
            when(bidRepository.findById(bidId).orElseThrow().getParcelKind())
                    .thenReturn(com.yadony.api.matching.ParcelKind.SHOPPING);

            service.getOrCreateByBidId(bidId, travelerId);

            String opened = "Vous pouvez vous écrire et envoyer des photos ici. "
                    + "Les messages vocaux et les appels s'ouvrent une fois la demande confirmée.";
            verify(firestoreService).addSystemMessage(eq("conv_" + bidId), text(opened));
            verify(firestoreService).createConversation(eq("conv_" + bidId),
                    argThat(data -> opened.equals(data.get("lastMessagePreview"))));
        }
    }

    private void stubTravelerOpensConversationOfBid(BidStatus status) {
        when(conversationRepository.findByBidIdAndParticipant(bidId, travelerId)).thenReturn(Optional.empty());
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, travelerId))
                .thenReturn(Optional.empty());
        BidEntity bid = mock(BidEntity.class);
        when(bid.getSenderId()).thenReturn(senderId);
        when(bid.getAnnouncementId()).thenReturn(UUID.randomUUID());
        org.mockito.Mockito.lenient().when(bid.getStatus()).thenReturn(status);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        com.yadony.api.matching.AnnouncementEntity ann = mock(com.yadony.api.matching.AnnouncementEntity.class);
        when(ann.getTravelerId()).thenReturn(travelerId);
        when(announcementRepository.findById(any())).thenReturn(Optional.of(ann));
        stubNewConversation();
    }

    @Test
    void getOrCreateByBidId_calledTwiceByTheTraveler_returnsTheSameConversation() {
        ConversationEntity created = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidIdAndParticipant(bidId, travelerId))
                .thenReturn(Optional.empty(), Optional.of(created));
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, travelerId))
                .thenReturn(Optional.empty());
        BidEntity bid = mock(BidEntity.class);
        when(bid.getSenderId()).thenReturn(senderId);
        when(bid.getAnnouncementId()).thenReturn(UUID.randomUUID());
        when(bid.getStatus()).thenReturn(BidStatus.PENDING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        com.yadony.api.matching.AnnouncementEntity ann = mock(com.yadony.api.matching.AnnouncementEntity.class);
        when(ann.getTravelerId()).thenReturn(travelerId);
        when(announcementRepository.findById(any())).thenReturn(Optional.of(ann));
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        when(conversationRepository.save(any())).thenReturn(created);

        ConversationEntity first = service.getOrCreateByBidId(bidId, travelerId);
        ConversationEntity second = service.getOrCreateByBidId(bidId, travelerId);

        assertThat(first).isSameAs(second);
        verify(conversationRepository, times(1)).save(any());
        verify(firestoreService, times(1)).createConversation(any(), anyMap());
    }

    // ── Acceptation d'une demande dont le fil a été ouvert plus tôt ──

    @Test
    void onBidAccepted_conversationOpenedEarly_postsAcceptedMessage() {
        ConversationEntity early = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(early));
        senderReadsEnglish();

        ConversationEntity result = service.onBidAccepted(bidId, senderId, travelerId);

        assertThat(result).isSameAs(early);
        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), text("Request accepted! You can now chat to arrange the handover."));
        verify(conversationRepository, never()).save(any());
    }

    @Test
    void onBidAccepted_withoutResolver_postsFrenchFallback() {
        ConversationEntity early = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(early));

        service.onBidAccepted(bidId, senderId, travelerId);

        verify(firestoreService).addSystemMessage(eq("conv_" + bidId), textContaining("Demande acceptée"));
    }

    @Test
    void onBidAccepted_noExistingConversation_createsItWithoutExtraMessage() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        when(conversationRepository.save(any()))
                .thenReturn(new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId));

        service.onBidAccepted(bidId, senderId, travelerId);

        verify(firestoreService, times(1)).addSystemMessage(eq("conv_" + bidId),
                text("Connexion établie ! Vous pouvez maintenant échanger pour organiser la remise."));
        verify(firestoreService, times(1)).addSystemMessage(anyString(), any());
    }

    @Test
    void onBidAccepted_promotedInquiry_postsNothingExtra() {
        ConversationEntity promoted = mock(ConversationEntity.class);
        when(promoted.getAskerId()).thenReturn(senderId);
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(promoted));

        service.onBidAccepted(bidId, senderId, travelerId);

        verify(firestoreService, never()).addSystemMessage(anyString(), any());
    }

    @Test
    void onBidAccepted_firestoreFailure_isSwallowed() {
        ConversationEntity early = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(early));
        doThrow(new RuntimeException("firestore down")).when(firestoreService).addSystemMessage(anyString(), any());

        ConversationEntity result = service.onBidAccepted(bidId, senderId, travelerId);

        assertThat(result).isSameAs(early);
    }

    // ── Fil en lecture seule quand la demande ne sera jamais acceptée ──

    private boolean readOnlyFor(BidStatus status, BidStatus cancelledFrom) {
        BidEntity bid = mock(BidEntity.class);
        lenient().when(bid.getStatus()).thenReturn(status);
        lenient().when(bid.getCancelledFromStatus()).thenReturn(cancelledFrom);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        return service.toResponse(conv, travelerId).readOnly();
    }

    @Test
    void toResponse_readOnly_whenBidRejected() {
        assertThat(readOnlyFor(BidStatus.REJECTED, null)).isTrue();
    }

    @Test
    void toResponse_readOnly_whenBidExpired() {
        assertThat(readOnlyFor(BidStatus.EXPIRED, null)).isTrue();
    }

    @Test
    void toResponse_readOnly_whenSenderCancelledBeforeAcceptance() {
        assertThat(readOnlyFor(BidStatus.CANCELLED, BidStatus.PENDING)).isTrue();
        assertThat(readOnlyFor(BidStatus.CANCELLED, BidStatus.PAYMENT_ESCROWED)).isTrue();
    }

    @Test
    void toResponse_notReadOnly_whenPendingAcceptedOrCancelledAfterAcceptance() {
        assertThat(readOnlyFor(BidStatus.PENDING, null)).isFalse();
        assertThat(readOnlyFor(BidStatus.PAYMENT_ESCROWED, null)).isFalse();
        assertThat(readOnlyFor(BidStatus.ACCEPTED, null)).isFalse();
        assertThat(readOnlyFor(BidStatus.CANCELLED, BidStatus.ACCEPTED)).isFalse();
    }

    @Test
    void isClosedByNeverAccepted_ignoresPromotedInquiryAndRecipientConversations() {
        BidEntity rejected = mock(BidEntity.class);
        lenient().when(rejected.getStatus()).thenReturn(BidStatus.REJECTED);
        ConversationEntity promoted = mock(ConversationEntity.class);
        when(promoted.getAskerId()).thenReturn(senderId);
        ConversationEntity recipient = mock(ConversationEntity.class);
        when(recipient.isRecipientConversation()).thenReturn(true);

        assertThat(ConversationService.isClosedByNeverAccepted(promoted, rejected)).isFalse();
        assertThat(ConversationService.isClosedByNeverAccepted(recipient, rejected)).isFalse();
        assertThat(ConversationService.isClosedByNeverAccepted(promoted, null)).isFalse();
    }

    @Test
    void toResponse_marksPhoneAvailable_whenDealActive_andNotWhenNot() {
        UserEntity traveler = mock(UserEntity.class);
        when(traveler.publicDisplayName()).thenReturn("Bob D.");
        lenient().when(traveler.getKycStatus()).thenReturn(KycStatus.VERIFIED);
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);

        // Deal actif (ACCEPTED) → joignable + rôle "Voyageur".
        BidEntity acceptedBid = mockBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(acceptedBid));
        var active = service.toResponse(conv, senderId);
        assertThat(active.otherParticipant().phoneAvailable()).isTrue();
        assertThat(active.otherParticipant().role()).isEqualTo("Voyageur");
        assertThat(active.otherParticipant().kycVerified()).isTrue();

        // Deal non actif (PENDING) → non joignable.
        BidEntity pendingBid = mockBid(BidStatus.PENDING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(pendingBid));
        var pending = service.toResponse(conv, senderId);
        assertThat(pending.otherParticipant().phoneAvailable()).isFalse();
    }

    @Test
    void toResponse_neverReadsPhoneNumber_evenWhenDealActive() {
        // Le numéro ne doit plus jamais transiter par une conversation : il s'obtient
        // uniquement via GET /bids/{bidId}/contact, au tap sur « appeler ».
        UserEntity traveler = mock(UserEntity.class);
        lenient().when(traveler.publicDisplayName()).thenReturn("Bob D.");
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        // Construit hors du when(...) : imbriquer le stubbing lève UnfinishedStubbing.
        BidEntity inTransit = mockBid(BidStatus.IN_TRANSIT);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(inTransit));
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);

        var response = service.toResponse(conv, senderId);

        assertThat(response.otherParticipant().phoneAvailable()).isTrue();
        verify(traveler, never()).getFirebaseUid();
    }

    @Test
    void toResponse_marksPhoneUnavailable_whenParticipantHidesNumber() {
        // Préférence « ne pas révéler mon numéro » : le bouton d'appel disparaît du
        // header du chat, mais la conversation elle-même reste ouverte — c'est
        // précisément le canal que l'utilisateur a choisi de garder.
        UserEntity traveler = mock(UserEntity.class);
        lenient().when(traveler.publicDisplayName()).thenReturn("Bob D.");
        when(traveler.isHidePhoneNumber()).thenReturn(true);
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        BidEntity accepted = mockBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(accepted));
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);

        var response = service.toResponse(conv, senderId);

        assertThat(response.otherParticipant().phoneAvailable()).isFalse();
        // Patronyme abrégé : ce DTO part vers l'interlocuteur, pas vers le back-office.
        assertThat(response.otherParticipant().name()).isEqualTo("Bob D.");
    }

    @Test
    void toResponse_mergesFirestoreLastMessage_whenMetaPresent() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        when(firestoreService.getConversationMeta(List.of("conv_" + bidId))).thenReturn(Map.of(
                "conv_" + bidId, Map.of(
                        "lastMessagePreview", "À demain !",
                        "lastMessageAt", "2026-07-14T17:03:56.739Z")));

        var response = service.toResponse(conv, senderId);

        assertThat(response.lastMessagePreview()).isEqualTo("À demain !");
        assertThat(response.lastMessageAt())
                .isEqualTo(java.time.LocalDateTime.of(2026, 7, 14, 17, 3, 56, 739_000_000));
    }

    @Test
    void toResponse_fallsBackToUpdatedAt_whenFirestoreMetaAbsent() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        when(firestoreService.getConversationMeta(List.of("conv_" + bidId))).thenReturn(Map.of());

        var response = service.toResponse(conv, senderId);

        assertThat(response.lastMessagePreview()).isNull();
        assertThat(response.lastMessageAt()).isEqualTo(conv.getUpdatedAt());
    }

    @Test
    void toResponse_fallsBackToUpdatedAt_whenLastMessageAtMalformed() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        when(firestoreService.getConversationMeta(List.of("conv_" + bidId))).thenReturn(Map.of(
                "conv_" + bidId, Map.of("lastMessageAt", "not-a-timestamp")));

        var response = service.toResponse(conv, senderId);

        assertThat(response.lastMessageAt()).isEqualTo(conv.getUpdatedAt());
    }

    @Test
    void toResponse_batchOverload_usesProvidedMap_withoutExtraFirestoreCall() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        Map<String, Map<String, Object>> meta = Map.of(
                "conv_" + bidId, Map.of("lastMessagePreview", "Merci beaucoup"));

        var response = service.toResponse(conv, senderId, meta);

        assertThat(response.lastMessagePreview()).isEqualTo("Merci beaucoup");
        verifyNoInteractions(firestoreService);
    }

    @Test
    void fetchConversationMeta_delegatesToFirestoreService() {
        List<String> ids = List.of("conv_a", "conv_b");
        when(firestoreService.getConversationMeta(ids)).thenReturn(Map.of());

        service.fetchConversationMeta(ids);

        verify(firestoreService).getConversationMeta(ids);
    }

    // ── Blocage : masquage symétrique et silencieux ───────────────────────────

    @Test
    void getOrCreateByBidId_returns404_whenCounterpartyHidden() {
        ConversationEntity existing = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidIdAndParticipant(bidId, senderId))
                .thenReturn(Optional.of(existing));
        doThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.NOT_FOUND,
                "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(senderId, travelerId);

        assertThatThrownBy(() -> service.getOrCreateByBidId(bidId, senderId))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                        .isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND));
    }

    @Test
    void getOrCreateByBidId_returnsConversation_whenTransactionStillActive() {
        // Transaction en cours : BlockVisibility ne masque rien, le fil reste ouvert
        // des deux côtés malgré le blocage.
        ConversationEntity existing = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidIdAndParticipant(bidId, senderId))
                .thenReturn(Optional.of(existing));

        ConversationEntity result = service.getOrCreateByBidId(bidId, senderId);

        assertThat(result).isSameAs(existing);
        verify(blockVisibility).assertVisible(senderId, travelerId);
    }

    @Test
    void getOrCreateByBidId_returns404_whenHidden_onCopyDeletedBySelf() {
        ConversationEntity deleted = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidIdAndParticipant(bidId, travelerId))
                .thenReturn(Optional.empty());
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, travelerId))
                .thenReturn(Optional.of(deleted));
        doThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.NOT_FOUND,
                "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(travelerId, senderId);

        assertThatThrownBy(() -> service.getOrCreateByBidId(bidId, travelerId))
                .isInstanceOf(YadonyBusinessException.class);
    }

    /** Chemin « copie supprimée par soi-même » quand rien n'est masqué : le fil est rendu
     *  tel quel, avec son drapeau, pour que l'appelant propose la restauration. */
    @Test
    void getOrCreateByBidId_rendLaCopieSupprimee_quandRienNestMasque() {
        ConversationEntity deleted = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByBidIdAndParticipant(bidId, travelerId))
                .thenReturn(Optional.empty());
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, travelerId))
                .thenReturn(Optional.of(deleted));

        ConversationEntity result = service.getOrCreateByBidId(bidId, travelerId);

        assertThat(result).isSameAs(deleted);
        verify(blockVisibility).assertVisible(travelerId, senderId);
    }

    /** Chemin de création : aucun fil n'existe encore et la contrepartie est masquée. */
    @Test
    void getOrCreateByBidId_refuseLaCreation_quandLaContrepartieEstMasquee() {
        UUID announcementId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setAnnouncementId(announcementId);
        com.yadony.api.matching.AnnouncementEntity announcement =
                new com.yadony.api.matching.AnnouncementEntity();
        announcement.setTravelerId(travelerId);

        when(conversationRepository.findByBidIdAndParticipant(bidId, senderId))
                .thenReturn(Optional.empty());
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, senderId))
                .thenReturn(Optional.empty());
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement));
        doThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.NOT_FOUND,
                "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(senderId, travelerId);

        assertThatThrownBy(() -> service.getOrCreateByBidId(bidId, senderId))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                        .isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND));
        // Aucun fil ne naît entre deux comptes masqués l'un pour l'autre.
        verify(conversationRepository, never()).save(any());
    }

    /** Chemin de création quand rien n'est masqué : le fil se crée normalement. */
    @Test
    void getOrCreateByBidId_creeLeFil_quandRienNestMasque() {
        UUID announcementId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setAnnouncementId(announcementId);
        com.yadony.api.matching.AnnouncementEntity announcement =
                new com.yadony.api.matching.AnnouncementEntity();
        announcement.setTravelerId(travelerId);
        ConversationEntity existing = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);

        when(conversationRepository.findByBidIdAndParticipant(bidId, senderId))
                .thenReturn(Optional.empty());
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, senderId))
                .thenReturn(Optional.empty());
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement));
        // Un fil deja cree pour ce bid : createConversationForBid le rend sans repasser
        // par Firestore, ce qui garde le test centre sur la garde de blocage.
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.of(existing));

        ConversationEntity result = service.getOrCreateByBidId(bidId, senderId);

        assertThat(result).isSameAs(existing);
        verify(blockVisibility, atLeastOnce()).assertVisible(senderId, travelerId);
    }

    /**
     * Régression Sentry YADONY-BACK-STAGING-1R : l'expéditeur a supprimé son compte
     * (filtré par @Where), aucun fil n'existe encore. Le voyageur reçoit un 404 métier,
     * plus un 500 NoSuchElementException.
     */
    @Test
    void getOrCreateByBidId_rend404_quandLExpediteurASupprimeSonCompte() {
        UUID announcementId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setAnnouncementId(announcementId);
        com.yadony.api.matching.AnnouncementEntity announcement =
                new com.yadony.api.matching.AnnouncementEntity();
        announcement.setTravelerId(travelerId);

        when(conversationRepository.findByBidIdAndParticipant(bidId, travelerId))
                .thenReturn(Optional.empty());
        when(conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, travelerId))
                .thenReturn(Optional.empty());
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement));
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        when(userRepository.findById(senderId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getOrCreateByBidId(bidId, travelerId))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
                    assertThat(ex.getErrorCode()).isEqualTo("conversation-counterpart-deleted");
                });
        verify(conversationRepository, never()).save(any());
        verifyNoInteractions(firestoreService);
    }

    @Test
    void createConversationForBid_rend404_quandLeVoyageurASupprimeSonCompte() {
        when(conversationRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        when(userRepository.findById(travelerId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.createConversationForBid(bidId, senderId, travelerId))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("conversation-counterpart-deleted"));
        verify(conversationRepository, never()).save(any());
    }

    @Test
    void createConversationForBid_refuses_whenParticipantsHiddenFromEachOther() {
        doThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.NOT_FOUND,
                "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(senderId, travelerId);

        assertThatThrownBy(() -> service.createConversationForBid(bidId, senderId, travelerId))
                .isInstanceOf(YadonyBusinessException.class);

        verify(conversationRepository, never()).save(any());
        verifyNoInteractions(firestoreService);
    }

    @Test
    void assertMessagingAllowed_checksTheCounterparty_fromTheActorPointOfView() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);

        service.assertMessagingAllowed(conv, travelerId);

        verify(blockVisibility).assertVisible(travelerId, senderId);
    }

    @Test
    void assertMessagingAllowed_propagates404_whenCounterpartyHidden() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        doThrow(new YadonyBusinessException(org.springframework.http.HttpStatus.NOT_FOUND,
                "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(senderId, travelerId);

        assertThatThrownBy(() -> service.assertMessagingAllowed(conv, senderId))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    void getArchivedConversations_dropsThreadsWithHiddenCounterparty() {
        UUID otherBidId = UUID.randomUUID();
        UUID hiddenTravelerId = UUID.randomUUID();
        ConversationEntity visible = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        ConversationEntity masked = new ConversationEntity(
                otherBidId, senderId, hiddenTravelerId, "conv_" + otherBidId);

        when(blockVisibility.hiddenUserIdsFor(senderId)).thenReturn(java.util.Set.of(hiddenTravelerId));
        when(conversationRepository.findArchivedByParticipant(eq(senderId), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(visible, masked)));
        when(firestoreService.getConversationMeta(anyList())).thenReturn(Map.of());
        when(bidRepository.findById(any())).thenReturn(Optional.empty());

        var result = service.getArchivedConversations(senderId);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).bidId()).isEqualTo(bidId);
    }

    // -------------------------------------------------------------------------
    // Statut du fil : un colis remis ou en route reste « En cours » côté app
    // -------------------------------------------------------------------------

    @Test
    void toResponse_mapsHandedOverAndInTransitToInTransit() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);

        BidEntity handedOver = mockBid(BidStatus.HANDED_OVER);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(handedOver));
        assertThat(service.toResponse(conv, senderId).bidStatus()).isEqualTo("IN_TRANSIT");

        BidEntity inTransit = mockBid(BidStatus.IN_TRANSIT);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(inTransit));
        assertThat(service.toResponse(conv, senderId).bidStatus()).isEqualTo("IN_TRANSIT");

        BidEntity arrived = mockBid(BidStatus.ARRIVED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(arrived));
        assertThat(service.toResponse(conv, senderId).bidStatus()).isEqualTo("TRIP_ARRIVED");
    }

    // -------------------------------------------------------------------------
    // État du colis pour le badge de la liste (FLUTTER-EZ)
    // -------------------------------------------------------------------------

    @Test
    void toResponse_exposesRawParcelStatus_alongsideTheDerivedBidStatus() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        BidEntity pending = mockBid(BidStatus.PAYMENT_ESCROWED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(pending));

        var response = service.toResponse(conv, senderId);

        assertThat(response.parcelStatus()).isEqualTo("PAYMENT_ESCROWED");
        // Le code dérivé reste inchangé : rien pour une demande pas encore acceptée.
        assertThat(response.bidStatus()).isNull();
        assertThat(response.returnPending()).isFalse();
    }

    @Test
    void toResponse_flagsReturnPending_untilTheParcelIsReturned() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        BidEntity cancelled = mockBid(BidStatus.CANCELLED);
        when(cancelled.getReturnDeadline()).thenReturn(java.time.LocalDateTime.now().plusDays(2));
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(cancelled));

        var awaiting = service.toResponse(conv, senderId);
        assertThat(awaiting.parcelStatus()).isEqualTo("CANCELLED");
        assertThat(awaiting.returnPending()).isTrue();

        when(cancelled.getReturnedAt()).thenReturn(java.time.LocalDateTime.now());
        assertThat(service.toResponse(conv, senderId).returnPending()).isFalse();
    }

    @Test
    void toResponse_withoutBid_hasNoParcelState() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        var response = service.toResponse(conv, senderId);

        assertThat(response.parcelStatus()).isNull();
        assertThat(response.returnPending()).isFalse();
    }

    // -------------------------------------------------------------------------
    // Tri de la liste : dernier message en tête, repli sur updated_at
    // -------------------------------------------------------------------------

    @Test
    void sortByLastActivity_putsMostRecentMessageFirst() throws Exception {
        ConversationEntity old = conversation("conv_old", "2026-09-01T10:00:00");
        ConversationEntity recent = conversation("conv_recent", "2026-09-01T10:00:00");
        ConversationEntity middle = conversation("conv_middle", "2026-09-01T10:00:00");
        Map<String, Map<String, Object>> meta = Map.of(
                "conv_old", Map.of("lastMessageAt", "2026-09-10T08:00:00Z"),
                "conv_recent", Map.of("lastMessageAt", "2026-09-29T07:55:00.123Z"),
                "conv_middle", Map.of("lastMessageAt", "2026-09-20T12:00:00Z"));

        List<ConversationEntity> sorted =
                ConversationService.sortByLastActivity(List.of(old, recent, middle), meta);

        assertThat(sorted).containsExactly(recent, middle, old);
    }

    @Test
    void sortByLastActivity_fallsBackOnUpdatedAt_andKeepsUndatedLast() throws Exception {
        // Sans document Firestore ni message, c'est updated_at qui date le fil ;
        // un lastMessageAt illisible retombe aussi sur updated_at.
        ConversationEntity withMessage = conversation("conv_msg", "2026-09-01T10:00:00");
        ConversationEntity updatedLately = conversation("conv_updated", "2026-09-25T10:00:00");
        ConversationEntity garbled = conversation("conv_garbled", "2026-09-15T10:00:00");
        ConversationEntity undated = conversation("conv_undated", null);
        Map<String, Map<String, Object>> meta = Map.of(
                "conv_msg", Map.of("lastMessageAt", "2026-09-20T10:00:00Z"),
                "conv_garbled", Map.of("lastMessageAt", "pas une date"));

        List<ConversationEntity> sorted = ConversationService.sortByLastActivity(
                List.of(undated, withMessage, garbled, updatedLately), meta);

        assertThat(sorted).containsExactly(updatedLately, withMessage, garbled, undated);
    }

    @Test
    void sortByLastActivity_isStableOnTies() throws Exception {
        ConversationEntity a = conversation("conv_a", "2026-09-01T10:00:00");
        ConversationEntity b = conversation("conv_b", "2026-09-01T10:00:00");

        List<ConversationEntity> first = ConversationService.sortByLastActivity(List.of(a, b), Map.of());
        List<ConversationEntity> second = ConversationService.sortByLastActivity(List.of(b, a), Map.of());

        assertThat(first).isEqualTo(second);
    }

    private ConversationEntity conversation(String firestoreId, String updatedAt) throws Exception {
        ConversationEntity c = new ConversationEntity(UUID.randomUUID(), senderId, travelerId, firestoreId);
        java.lang.reflect.Field id = c.getClass().getSuperclass().getDeclaredField("id");
        id.setAccessible(true);
        id.set(c, UUID.randomUUID());
        if (updatedAt != null) {
            java.lang.reflect.Field updated = c.getClass().getSuperclass().getDeclaredField("updatedAt");
            updated.setAccessible(true);
            updated.set(c, java.time.LocalDateTime.parse(updatedAt));
        }
        return c;
    }

    private BidEntity mockBid(BidStatus status) {
        BidEntity b = mock(BidEntity.class);
        when(b.getStatus()).thenReturn(status);
        when(b.getWeightKg()).thenReturn(null);
        when(b.getAnnouncementId()).thenReturn(UUID.randomUUID());
        return b;
    }

    /**
     * L'entité est mockée, donc {@code publicDisplayName()} doit être stubbé explicitement :
     * stubber seulement getFirstName/getLastName laisserait le nom à null, la vraie méthode
     * n'étant jamais exécutée sur un mock.
     */
    private UserEntity mockUser(UUID id, String first, String last, String uid) {
        UserEntity u = mock(UserEntity.class);
        lenient().when(u.getId()).thenReturn(id);
        lenient().when(u.getFirstName()).thenReturn(first);
        lenient().when(u.getLastName()).thenReturn(last);
        lenient().when(u.publicDisplayName()).thenReturn(shortName(first, last));
        lenient().when(u.getFirebaseUid()).thenReturn(uid);
        return u;
    }

    /** Reproduit le format de UserEntity.publicDisplayName() : « Prénom N. ». */
    private static String shortName(String first, String last) {
        if (first == null || first.isBlank()) {
            return "user1785153600";
        }
        return (last == null || last.isBlank()) ? first : first + " " + last.charAt(0) + ".";
    }

    // ── Sourdine (FLUTTER-CM) ────────────────────────────────────────────────

    @Test
    void muteNotifications_mutesForCallerOnly_andAudits() {
        UUID convId = UUID.randomUUID();
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByIdAndParticipantIgnoreArchived(convId, senderId)).thenReturn(Optional.of(conv));

        service.muteNotifications(convId, senderId);

        assertThat(conv.isNotificationsMutedBy(senderId)).isTrue();
        assertThat(conv.isNotificationsMutedBy(travelerId)).isFalse();
        verify(conversationRepository).save(conv);
        verify(auditService).log("conversation", convId, "CONVERSATION_NOTIFICATIONS_MUTED", senderId, Map.of());
    }

    @Test
    void muteNotifications_alreadyMuted_isNoOp() {
        UUID convId = UUID.randomUUID();
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        conv.muteNotificationsForUser(travelerId);
        when(conversationRepository.findByIdAndParticipantIgnoreArchived(convId, travelerId)).thenReturn(Optional.of(conv));

        service.muteNotifications(convId, travelerId);

        verify(conversationRepository, never()).save(any());
        verifyNoInteractions(auditService);
    }

    @Test
    void unmuteNotifications_unmutes_andAudits() {
        UUID convId = UUID.randomUUID();
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        conv.muteNotificationsForUser(travelerId);
        when(conversationRepository.findByIdAndParticipantIgnoreArchived(convId, travelerId)).thenReturn(Optional.of(conv));

        service.unmuteNotifications(convId, travelerId);

        assertThat(conv.isNotificationsMutedBy(travelerId)).isFalse();
        verify(conversationRepository).save(conv);
        verify(auditService).log("conversation", convId, "CONVERSATION_NOTIFICATIONS_UNMUTED", travelerId, Map.of());
    }

    @Test
    void unmuteNotifications_notMuted_isNoOp() {
        UUID convId = UUID.randomUUID();
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(conversationRepository.findByIdAndParticipantIgnoreArchived(convId, senderId)).thenReturn(Optional.of(conv));

        service.unmuteNotifications(convId, senderId);

        verify(conversationRepository, never()).save(any());
        verifyNoInteractions(auditService);
    }

    @Test
    void muteAndUnmute_nonParticipant_get403_withoutSideEffects() {
        UUID convId = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        when(conversationRepository.findByIdAndParticipantIgnoreArchived(convId, stranger)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.muteNotifications(convId, stranger))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .extracting(e -> ((org.springframework.web.server.ResponseStatusException) e).getStatusCode().value())
                .isEqualTo(403);
        assertThatThrownBy(() -> service.unmuteNotifications(convId, stranger))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verify(conversationRepository, never()).save(any());
        verifyNoInteractions(auditService);
    }

    @Test
    void toResponse_exposesOnlyTheCallersOwnMute() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        conv.muteNotificationsForUser(senderId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        lenient().when(firestoreService.getConversationMeta(any())).thenReturn(Map.of());

        assertThat(service.toResponse(conv, senderId).notificationsMuted()).isTrue();
        assertThat(service.toResponse(conv, travelerId).notificationsMuted()).isFalse();
    }
    @Test
    void toResponse_portsTripTransportModeFromAnnouncement() {
        UUID announcementId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setAnnouncementId(announcementId);
        bid.setStatus(BidStatus.ACCEPTED);
        com.yadony.api.matching.AnnouncementEntity announcement =
                new com.yadony.api.matching.AnnouncementEntity();
        announcement.setTravelerId(travelerId);
        announcement.setTransportMode(com.yadony.api.matching.TransportMode.BOAT);
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement));
        lenient().when(firestoreService.getConversationMeta(any())).thenReturn(Map.of());

        ConversationResponse response = service.toResponse(conv, senderId);

        assertThat(response.tripTransportMode()).isEqualTo("BOAT");
    }

    @Test
    void toResponse_tripTransportModeNullWithoutBid() {
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());
        lenient().when(firestoreService.getConversationMeta(any())).thenReturn(Map.of());

        assertThat(service.toResponse(conv, senderId).tripTransportMode()).isNull();
    }

    @Test
    void toResponse_tripTransportModeNullWhenAnnouncementHasNoMode() {
        UUID announcementId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setAnnouncementId(announcementId);
        bid.setStatus(BidStatus.ACCEPTED);
        com.yadony.api.matching.AnnouncementEntity announcement =
                new com.yadony.api.matching.AnnouncementEntity();
        announcement.setTravelerId(travelerId);
        announcement.setTransportMode(null);
        ConversationEntity conv = new ConversationEntity(bidId, senderId, travelerId, "conv_" + bidId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement));
        lenient().when(firestoreService.getConversationMeta(any())).thenReturn(Map.of());

        assertThat(service.toResponse(conv, senderId).tripTransportMode()).isNull();
    }
}
