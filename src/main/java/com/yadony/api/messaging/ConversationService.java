package com.yadony.api.messaging;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.CallAvailability;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.DepartureRules;
import com.yadony.api.messaging.dto.ConversationResponse;
import com.yadony.api.messaging.dto.ParticipantDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);

    private final ConversationRepository conversationRepository;
    private final FirestoreService firestoreService;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final StorageService storageService;
    private final BlockVisibility blockVisibility;
    private final CallAvailability callAvailability;
    private final ConversationMediaPolicy mediaPolicy;
    private final MessagingImageRetentionService imageRetention;

    /** Délai d'effacement des messages après livraison, exposé à l'app (cf. ConversationMessagePurgeService). */
    private int messagePurgeAfterDays = 3;
    private com.yadony.api.common.i18n.MessagesResolver messagesResolver;

    /** Statuts où un appel peut être permis ; la fenêtre exacte (J+3 après livraison) reste à calls/. */
    private static final java.util.Set<BidStatus> CALL_CANDIDATE_STATUSES = java.util.EnumSet.of(
            BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED, BidStatus.COMPLETED);

    public ConversationService(ConversationRepository conversationRepository,
                                FirestoreService firestoreService,
                                UserRepository userRepository,
                                AuditService auditService,
                                BidRepository bidRepository,
                                AnnouncementRepository announcementRepository,
                                StorageService storageService,
                                BlockVisibility blockVisibility,
                                CallAvailability callAvailability,
                                ConversationMediaPolicy mediaPolicy,
                                MessagingImageRetentionService imageRetention) {
        this.conversationRepository = conversationRepository;
        this.firestoreService = firestoreService;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.storageService = storageService;
        this.blockVisibility = blockVisibility;
        this.callAvailability = callAvailability;
        this.mediaPolicy = mediaPolicy;
        this.imageRetention = imageRetention;
    }

    @org.springframework.beans.factory.annotation.Value("${yadony.messaging.purge-after-delivery-days:3}")
    void setMessagePurgeAfterDays(int days) {
        this.messagePurgeAfterDays = days;
    }

    /**
     * Injection par setter et non par constructeur : huit classes de test construisent ce service
     * à la main. Sans résolveur (tests), les messages système retombent sur le français.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMessagesResolver(com.yadony.api.common.i18n.MessagesResolver messagesResolver) {
        this.messagesResolver = messagesResolver;
    }

    @Transactional
    public ConversationEntity getOrCreateByBidId(UUID bidId, UUID requestingUserId) {
        // Return the conversation if it's still visible to the requesting user
        Optional<ConversationEntity> accessible =
            conversationRepository.findByBidIdAndParticipant(bidId, requestingUserId);
        if (accessible.isPresent()) {
            // Un fil dont la contrepartie est masquée n'existe plus pour l'appelant : 404
            // silencieux. La transaction en cours est déjà l'exception portée par
            // BlockVisibility, si bien qu'un colis en cours d'acheminement passe toujours.
            blockVisibility.assertVisible(requestingUserId, otherUserId(accessible.get(), requestingUserId));
            return accessible.get();
        }

        // The requesting user deleted their copy — return it anyway with deletedBySelf flag
        // so the caller can offer a "Restore" option instead of throwing GONE.
        Optional<ConversationEntity> deletedBySelf =
            conversationRepository.findByBidIdAndParticipantIgnoreDeleted(bidId, requestingUserId);
        if (deletedBySelf.isPresent()) {
            blockVisibility.assertVisible(requestingUserId, otherUserId(deletedBySelf.get(), requestingUserId));
            return deletedBySelf.get();
        }

        // No conversation yet → create one (verify the user belongs to this bid)
        BidEntity bid = bidRepository.findById(bidId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Bid not found"));
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Announcement not found"));

        UUID senderId  = bid.getSenderId();
        UUID travelerId = announcement.getTravelerId();

        if (!requestingUserId.equals(senderId) && !requestingUserId.equals(travelerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied");
        }

        // Aucune conversation ne s'ouvre entre deux comptes masqués l'un pour l'autre.
        blockVisibility.assertVisible(requestingUserId,
            requestingUserId.equals(senderId) ? travelerId : senderId);

        // Le statut vient du bid déjà chargé ici : une demande encore en attente ouvre un fil de
        // questions, sans promesse de remise.
        if (bid.getParcelKind() == com.yadony.api.matching.ParcelKind.SHOPPING) {
            return openShoppingConversation(bidId, senderId, travelerId);
        }
        boolean beforeAcceptance = bid.getStatus() == BidStatus.PENDING
                || bid.getStatus() == BidStatus.PAYMENT_ESCROWED;
        return createConversationForBid(bidId, senderId, travelerId, beforeAcceptance);
    }

    @Transactional
    public ConversationEntity restoreConversation(UUID conversationId, UUID requestingUserId) {
        ConversationEntity conv = conversationRepository
            .findByIdAndParticipantIgnoreDeleted(conversationId, requestingUserId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied"));

        if (!conv.isDeletedByUser(requestingUserId)) {
            return conv; // Nothing to restore
        }

        conv.restoreForUser(requestingUserId);
        conversationRepository.save(conv);

        auditService.log("conversation", conversationId, "CONVERSATION_RESTORED", requestingUserId,
            Map.of("firestoreId", conv.getFirestoreConversationId()));

        // Clear Firestore deletedAt so the other party's read-only state clears on next load
        try {
            firestoreService.clearConversationDeleted(conv.getFirestoreConversationId());
        } catch (Exception e) {
            log.warn("Firestore clearConversationDeleted failed for {}: {}", conversationId, e.getMessage());
        }

        return conv;
    }

    /**
     * Ouvre (ou retrouve) la conversation de questions d'un demandeur avec le propriétaire d'une
     * annonce, avant toute réservation. Idempotent : un fil ouvert du couple (même déjà promu en
     * conversation de réservation) est renvoyé tel quel, ce qui évite l'index unique des fils INQUIRY.
     */
    @Transactional
    public ConversationEntity getOrCreateInquiry(UUID askerId, UUID announcementId) {
        Optional<ConversationEntity> existing =
            conversationRepository.findByAskerAndAnnouncement(askerId, announcementId);
        if (existing.isPresent()) {
            // Un fil dont la contrepartie est masquée n'existe plus pour l'appelant : 404 silencieux.
            blockVisibility.assertVisible(askerId, otherUserId(existing.get(), askerId));
            // L'app écrira son compteur d'après cette réponse (état base) : Firestore doit dire pareil.
            reconcileInquiryFirestore(existing.get());
            return existing.get();
        }

        UserEntity asker = userRepository.findById(askerId)
            .orElseThrow(ConversationService::kycRequired);
        if (asker.getKycStatus() != KycStatus.VERIFIED) {
            throw kycRequired();
        }
        if (asker.isMessagingMuted(Instant.now())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "messaging-muted", "problem.inquiry-messaging-muted");
        }

        AnnouncementEntity announcement = announcementRepository.findById(announcementId)
            .orElseThrow(ConversationService::announcementNotFound);
        UUID ownerId = announcement.getTravelerId();
        // Blocage et brouillon restent silencieux : même 404 qu'une annonce inconnue.
        if (blockVisibility.isHidden(askerId, ownerId) || announcement.getStatus() == AnnouncementStatus.DRAFT) {
            throw announcementNotFound();
        }
        if (askerId.equals(ownerId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "inquiry-own-announcement", "problem.inquiry-own-announcement");
        }
        // Liste blanche : seul un trajet ACTIVE ouvre une conversation de questions.
        if (announcement.getStatus() != AnnouncementStatus.ACTIVE
                || announcement.isHidden()
                || DepartureRules.hasDeparted(announcement, Instant.now())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "inquiry-announcement-closed", "problem.inquiry-announcement-closed");
        }

        UserEntity owner = userRepository.findById(ownerId)
            .orElseThrow(ConversationService::counterpartDeleted);

        // Identifiant provisoire : l'UUID de la conversation n'existe qu'après l'insertion.
        // Une violation de conversations_inquiry_active_idx (double premier appel concurrent)
        // remonte telle quelle : la transaction est avortée, l'appelant la reprend hors transaction.
        ConversationEntity saved = conversationRepository.saveAndFlush(ConversationEntity.forInquiry(
            askerId, announcementId, ownerId, "conv_inq_pending_" + UUID.randomUUID()));
        String firestoreId = "conv_inq_" + saved.getId();
        saved.assignFirestoreConversationId(firestoreId);

        auditService.log("conversation", saved.getId(), "INQUIRY_CREATED", askerId,
            Map.of("announcementId", announcementId.toString(), "firestoreId", firestoreId));

        createInquiryParent(firestoreId, asker, owner, announcementId);
        return saved;
    }

    /**
     * Ouvre (ou retrouve) la question d'un demandeur à un voyageur GP Pro, SANS trajet : la
     * conversation est rattachée au voyageur ({@code traveler_id}), {@code announcement_id} reste nul
     * jusqu'à ce que le demandeur crée une demande sur l'un de ses trajets (promotion). Idempotent :
     * une question sans trajet déjà ouverte pour le couple est rendue telle quelle ; deux premiers
     * appels simultanés violent {@code conversations_inquiry_traveler_active_idx}, l'appelant reprend.
     *
     * <p>Mêmes contrôles que la question sur un trajet (KYC, sourdine, blocage). Un voyageur inconnu
     * et un voyageur bloqué rendent le même 404 {@code user-not-found}.
     */
    @Transactional
    public ConversationEntity getOrCreateTravelerInquiry(UUID askerId, UUID travelerId) {
        Optional<ConversationEntity> existing = conversationRepository.findOpenTravelerInquiry(askerId, travelerId);
        if (existing.isPresent()) {
            blockVisibility.assertVisible(askerId, otherUserId(existing.get(), askerId));
            reconcileInquiryFirestore(existing.get());
            return existing.get();
        }

        UserEntity asker = userRepository.findById(askerId)
            .orElseThrow(ConversationService::kycRequired);
        if (asker.getKycStatus() != KycStatus.VERIFIED) {
            throw kycRequired();
        }
        if (asker.isMessagingMuted(Instant.now())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "messaging-muted", "problem.inquiry-messaging-muted");
        }
        if (askerId.equals(travelerId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "inquiry-own-profile", "problem.inquiry-own-profile");
        }
        UserEntity traveler = userRepository.findById(travelerId)
            .orElseThrow(ConversationService::userNotFound);
        // Blocage silencieux : même 404 qu'un compte inconnu.
        if (blockVisibility.isHidden(askerId, travelerId)) {
            throw userNotFound();
        }
        if (!traveler.isGpPro()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "inquiry-traveler-not-gp-pro", "problem.inquiry-traveler-not-gp-pro");
        }

        ConversationEntity saved = conversationRepository.saveAndFlush(ConversationEntity.forInquiry(
            askerId, null, travelerId, "conv_inq_pending_" + UUID.randomUUID()));
        String firestoreId = "conv_inq_" + saved.getId();
        saved.assignFirestoreConversationId(firestoreId);

        auditService.log("conversation", saved.getId(), "INQUIRY_CREATED", askerId,
            Map.of("travelerId", travelerId.toString(), "firestoreId", firestoreId));

        createInquiryParent(firestoreId, asker, traveler, null);
        return saved;
    }

    /** Document parent Firestore d'une question ; {@code announcementId} nul : question sans trajet. */
    private void createInquiryParent(String firestoreId, UserEntity asker, UserEntity owner, UUID announcementId) {
        try {
            String now = Instant.now().toString();
            Map<String, Object> data = new java.util.HashMap<>();
            data.put("senderId", asker.getFirebaseUid());
            data.put("travelerId", owner.getFirebaseUid());
            data.put("askerId", asker.getFirebaseUid());
            data.put("kind", "INQUIRY");
            data.put("quotaLifted", false);
            if (announcementId != null) {
                data.put("announcementId", announcementId.toString());
            }
            data.put("senderName", fullName(asker));
            data.put("travelerName", fullName(owner));
            data.put("createdAt", now);
            data.put("lastMessageAt", now);
            // Aucun aperçu (un texte en dur serait en français pour tous) : l'app affiche sa propre note
            // d'introduction tant qu'aucun message n'a été échangé.
            data.put("lastMessagePreview", null);
            firestoreService.createConversation(firestoreId, data);
        } catch (Exception e) {
            log.warn("Firestore inquiry init failed for {}: {}", firestoreId, e.getMessage());
        }
    }

    /**
     * Rattache la conversation de questions du couple (demandeur, annonce) à la demande qui vient
     * d'être créée : elle devient la conversation de réservation du bid (même identifiant
     * Firestore, historique conservé) et le plafond de messages est levé. Sans effet (faux) s'il
     * n'y a pas de fil INQUIRY ouvert pour le couple, s'il est déjà promu, si l'un des deux
     * participants l'a supprimé (un fil neuf s'ouvrira à l'acceptation), ou si le bid a déjà
     * son propre fil. L'échec Firestore est journalisé : la base reste à jour, et le rattrapage
     * {@link #reconcileInquiryFirestore} réaligne le parent Firestore au prochain message, au
     * prochain appel de la route ou à l'acceptation.
     *
     * @return vrai si CET appel a promu le fil
     */
    @Transactional
    public boolean promoteInquiryToBid(UUID askerId, UUID announcementId, UUID bidId) {
        Optional<ConversationEntity> found =
            conversationRepository.findByAskerAndAnnouncement(askerId, announcementId);
        if (found.isEmpty()) {
            // Aucune question liée à ce trajet : la question sans trajet posée au voyageur (GP Pro)
            // devient la conversation de cette demande. Jamais deux fils.
            return promoteTravelerInquiryToBid(askerId, announcementId, bidId);
        }
        if (!found.get().isInquiry()) {
            return false;
        }
        if (conversationRepository.findByBidId(bidId).isPresent()) {
            return false;
        }
        ConversationEntity conv = found.get();
        // UPDATE gardé, pas save() d'une entité lue plus tôt : une réservation de purge posée entre la
        // lecture et le flush ne doit pas être défaite (0 ligne : purgée, fermée ou déjà promue).
        if (conversationRepository.promoteInquiryGuarded(conv.getId(), bidId,
                LocalDateTime.now(ZoneOffset.UTC)) == 0) {
            return false;
        }

        auditService.log("conversation", conv.getId(), "INQUIRY_PROMOTED", askerId,
            Map.of("bidId", bidId.toString(), "announcementId", announcementId.toString()));

        try {
            firestoreService.updateConversation(conv.getFirestoreConversationId(), Map.of(
                "kind", ConversationKind.SENDER_TRAVELER.name(),
                "quotaLifted", true,
                "bidId", bidId.toString()));
        } catch (Exception e) {
            log.error("Firestore promotion update failed for conversation {} (bid {}): {}",
                conv.getFirestoreConversationId(), bidId, e.getMessage());
        }
        return true;
    }

    /**
     * Promotion de la question sans trajet du couple (demandeur, propriétaire de l'annonce) : bid,
     * annonce, type SENDER_TRAVELER et quota levé, en un UPDATE gardé. Firestore reçoit en plus
     * {@code announcementId}. Faux si l'annonce est inconnue, s'il n'y a pas de question sans trajet
     * ouverte, si le bid a déjà son fil, ou si la garde refuse (supprimée par l'un des deux, déjà promue).
     */
    private boolean promoteTravelerInquiryToBid(UUID askerId, UUID announcementId, UUID bidId) {
        Optional<UUID> ownerId = announcementRepository.findById(announcementId).map(AnnouncementEntity::getTravelerId);
        if (ownerId.isEmpty()) {
            return false;
        }
        Optional<ConversationEntity> found = conversationRepository.findOpenTravelerInquiry(askerId, ownerId.get());
        if (found.isEmpty()) {
            return false;
        }
        if (conversationRepository.findByBidId(bidId).isPresent()) {
            return false;
        }
        ConversationEntity conv = found.get();
        if (conversationRepository.promoteTravelerInquiryGuarded(conv.getId(), bidId, announcementId,
                LocalDateTime.now(ZoneOffset.UTC)) == 0) {
            return false;
        }

        auditService.log("conversation", conv.getId(), "INQUIRY_PROMOTED", askerId,
            Map.of("bidId", bidId.toString(), "announcementId", announcementId.toString(),
                "travelerId", ownerId.get().toString()));

        try {
            firestoreService.updateConversation(conv.getFirestoreConversationId(), Map.of(
                "kind", ConversationKind.SENDER_TRAVELER.name(),
                "quotaLifted", true,
                "bidId", bidId.toString(),
                "announcementId", announcementId.toString()));
        } catch (Exception e) {
            log.error("Firestore promotion update failed for conversation {} (bid {}): {}",
                conv.getFirestoreConversationId(), bidId, e.getMessage());
        }
        return true;
    }

    /** Statuts d'un bid qui n'engagent plus personne : seuls ceux-là n'empêchent pas le reverrouillage. */
    private static final List<BidStatus> NEVER_BOOKED_TERMINAL_STATUSES = List.of(
        BidStatus.REJECTED, BidStatus.CANCELLED, BidStatus.EXPIRED, BidStatus.NEGOTIATION_CLOSED);

    /**
     * La demande rattachée à la conversation s'est terminée SANS avoir jamais été acceptée :
     * la conversation redevient une conversation de questions (plafond de messages réappliqué,
     * plus de bid). L'APPELANT garantit « jamais acceptée » (statut d'avant porté par
     * l'événement, ou expiration antérieure à l'acceptation par construction) : ici, seules
     * les gardes propres à la conversation. Sans effet (faux) si la conversation n'est pas une
     * conversation promue ouverte (une conversation née à l'acceptation n'a pas d'{@code asker_id}),
     * ou si le même demandeur a encore une autre demande vivante sur la même annonce. Le
     * compteur {@code inquiryQuota/{convId}} n'est JAMAIS touché : un demandeur à 10 messages
     * reste bloqué. L'échec Firestore est journalisé, la base fait foi.
     *
     * @return vrai si CET appel a reverrouillé le fil
     */
    @Transactional
    public boolean relockInquiry(UUID bidId) {
        Optional<ConversationEntity> found = conversationRepository.findByBidId(bidId);
        if (found.isEmpty()) {
            return false;
        }
        ConversationEntity conv = found.get();
        if (conv.getKind() != ConversationKind.SENDER_TRAVELER || conv.isClosed()
                || conv.getAskerId() == null || conv.getAnnouncementId() == null) {
            return false;
        }
        if (bidRepository.existsByAnnouncementIdAndSenderIdAndStatusNotIn(
                conv.getAnnouncementId(), conv.getAskerId(), NEVER_BOOKED_TERMINAL_STATUSES)) {
            return false;
        }
        if (conversationRepository.relockInquiryGuarded(conv.getId(), LocalDateTime.now(ZoneOffset.UTC)) == 0) {
            return false;
        }

        // Acteur null : action système, comme les expirations qui la déclenchent.
        auditService.log("conversation", conv.getId(), "INQUIRY_RELOCKED", null,
            Map.of("bidId", bidId.toString(), "announcementId", conv.getAnnouncementId().toString()));

        try {
            Map<String, Object> fields = new java.util.HashMap<>();
            fields.put("kind", ConversationKind.INQUIRY.name());
            fields.put("quotaLifted", false);
            fields.put("bidId", com.google.cloud.firestore.FieldValue.delete());
            firestoreService.updateConversation(conv.getFirestoreConversationId(), fields);
        } catch (Exception e) {
            log.error("Firestore relock update failed for conversation {} (bid {}): {}",
                conv.getFirestoreConversationId(), bidId, e.getMessage());
        }
        return true;
    }

    private static YadonyBusinessException announcementNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found");
    }

    private static YadonyBusinessException userNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found");
    }

    private static YadonyBusinessException kycRequired() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "kyc-required", "problem.inquiry-kyc-required");
    }

    /**
     * La demande liée à ce fil n'a jamais été acceptée et ne le sera plus (refusée, expirée, ou
     * annulée par l'expéditeur avant l'acceptation) : le fil du colis, ouvert plus tôt pour des
     * questions, devient lecture seule pour les deux. Ni la conversation destinataire, ni un fil de
     * questions promu (demandeur renseigné, géré par {@link #relockInquiry}) ne sont concernés.
     */
    static boolean isClosedByNeverAccepted(ConversationEntity conv, BidEntity bid) {
        if (conv == null || bid == null || conv.isRecipientConversation() || conv.getAskerId() != null) {
            return false;
        }
        BidStatus status = bid.getStatus();
        if (status == BidStatus.REJECTED || status == BidStatus.EXPIRED) {
            return true;
        }
        BidStatus from = bid.getCancelledFromStatus();
        return status == BidStatus.CANCELLED
            && (from == BidStatus.PENDING || from == BidStatus.PAYMENT_ESCROWED);
    }

    static final String ACCEPTED_AFTER_QUESTIONS_KEY = "conversation.bid-accepted-after-questions";
    private static final String ACCEPTED_AFTER_QUESTIONS_FALLBACK =
        "Demande acceptée ! Vous pouvez maintenant échanger pour organiser la remise.";

    /**
     * Acceptation d'une demande : crée la conversation du colis, ou reprend celle que le voyageur a
     * ouverte plus tôt pour poser ses questions ; dans ce second cas, un message le dit aux deux.
     * Un fil de questions promu (demandeur renseigné) a son propre parcours : rien n'y est ajouté.
     * Le message est un bonus : son échec ne remonte pas.
     */
    @Transactional
    public ConversationEntity onBidAccepted(UUID bidId, UUID senderId, UUID travelerId) {
        Optional<ConversationEntity> before = conversationRepository.findByBidId(bidId);
        ConversationEntity conv = createConversationForBid(bidId, senderId, travelerId);
        if (before.isPresent() && before.get().getAskerId() == null) {
            try {
                String text = messagesResolver == null
                    ? ACCEPTED_AFTER_QUESTIONS_FALLBACK
                    : messagesResolver.forUser(senderId).get(ACCEPTED_AFTER_QUESTIONS_KEY);
                firestoreService.addSystemMessage(conv.getFirestoreConversationId(), text);
            } catch (Exception e) {
                log.warn("Message d'acceptation non posté pour le bid {} : {}", bidId, e.getMessage());
            }
        }
        return conv;
    }

    /** Conversation d'un colis accepté. Ne lit jamais le bid : voir la variante à quatre paramètres. */
    @Transactional
    public ConversationEntity createConversationForBid(UUID bidId, UUID senderId, UUID travelerId) {
        return createConversationForBid(bidId, senderId, travelerId, false);
    }

    /**
     * @param beforeAcceptance la demande attend encore la réponse du voyageur (fil ouvert pour ses
     *     questions). Donné par l'appelant et non relu sur le bid : à l'acceptation, l'événement part
     *     avant le commit, et une relecture y trouverait encore {@code PENDING}.
     */
    @Transactional
    public ConversationEntity createConversationForBid(UUID bidId, UUID senderId, UUID travelerId,
                                                       boolean beforeAcceptance) {
        return createConversationForBid(bidId, senderId, travelerId,
                beforeAcceptance ? Welcome.QUESTIONS : Welcome.CONNECTED);
    }

    /**
     * Conversation d'un achat en ligne, la même de la demande à la livraison (refonte R3) : reprise si elle existe,
     * sinon ouverte avec un accueil qui dit quand viennent les vocaux et les appels. Ses étapes suivantes y sont
     * écrites par {@link ShoppingMilestoneConversationListener}.
     */
    @Transactional
    public ConversationEntity openShoppingConversation(UUID bidId, UUID senderId, UUID travelerId) {
        return createConversationForBid(bidId, senderId, travelerId, Welcome.SHOPPING);
    }

    /** Premier message d'une conversation de colis, selon le moment où elle s'ouvre. */
    private enum Welcome { CONNECTED, QUESTIONS, SHOPPING }

    private ConversationEntity createConversationForBid(UUID bidId, UUID senderId, UUID travelerId, Welcome kind) {
        // Le masquage étant symétrique, le sens de la vérification n'a pas d'importance :
        // si l'un des deux a bloqué l'autre et qu'aucune transaction ne les lie, aucun fil
        // ne doit naître. Sur le chemin « bid accepté », la transaction est active, donc
        // isHidden rend faux et la conversation se crée normalement.
        blockVisibility.assertVisible(senderId, travelerId);

        Optional<ConversationEntity> existing = conversationRepository.findByBidId(bidId);
        // Fil de questions promu à la demande : si l'écriture Firestore de la promotion a échoué,
        // l'acceptation est le moment de lever enfin le plafond côté règles.
        existing.filter(c -> c.getAskerId() != null).ifPresent(this::reconcileInquiryFirestore);

        return existing.orElseGet(() -> {
            String firestoreId = "conv_" + bidId;

            // Un compte supprimé est filtré par @Where : son fil ne peut plus naître.
            // Cas réel (Sentry YADONY-BACK-STAGING-1R) : colis livré, expéditeur parti
            // depuis, le voyageur ouvre le colis et recevait un 500, rejoué trois fois.
            UserEntity sender   = userRepository.findById(senderId)
                .orElseThrow(ConversationService::counterpartDeleted);
            UserEntity traveler = userRepository.findById(travelerId)
                .orElseThrow(ConversationService::counterpartDeleted);

            ConversationEntity entity = new ConversationEntity(bidId, senderId, travelerId, firestoreId);
            ConversationEntity saved  = conversationRepository.save(entity);
            // Fil ouvert par le voyageur AVANT sa décision : l'accueil ne parle pas encore de remise.
            String welcome = switch (kind) {
                case QUESTIONS -> questionsBeforeAcceptanceMessage(senderId);
                case SHOPPING -> shoppingOpenedMessage(senderId);
                case CONNECTED -> "Connexion établie ! Vous pouvez maintenant échanger pour organiser la remise.";
            };
            String preview = kind == Welcome.CONNECTED ? "Connexion établie !" : welcome;

            auditService.log("conversation", saved.getId(), "CONVERSATION_CREATED", senderId,
                Map.of("bidId", bidId.toString(), "firestoreId", firestoreId));

            try {
                String now = Instant.now().toString();
                Map<String, Object> data = Map.of(
                    "bidId",               bidId.toString(),
                    "senderId",            sender.getFirebaseUid(),
                    "travelerId",          traveler.getFirebaseUid(),
                    "senderName",          fullName(sender),
                    "travelerName",        fullName(traveler),
                    "createdAt",           now,
                    "lastMessageAt",       now,
                    "lastMessagePreview",  preview
                );
                firestoreService.createConversation(firestoreId, data);
                firestoreService.addSystemMessage(firestoreId, welcome);
            } catch (Exception e) {
                log.warn("Firestore conversation init failed for bid {}: {}", bidId, e.getMessage());
            }

            return saved;
        });
    }

    static final String QUESTIONS_BEFORE_ACCEPTANCE_KEY = "conversation.questions-before-acceptance";
    private static final String QUESTIONS_BEFORE_ACCEPTANCE_FALLBACK =
        "Vous pouvez poser vos questions avant de décider. Le numéro de téléphone reste masqué jusqu'à l'acceptation.";

    static final String SHOPPING_OPENED_KEY = "conversation.shopping.opened";
    private static final String SHOPPING_OPENED_FALLBACK =
        "Vous pouvez vous écrire et envoyer des photos ici. "
            + "Les messages vocaux et les appels s'ouvrent une fois la demande confirmée.";

    /** Message d'accueil de la discussion d'un achat en ligne, dans la langue de l'expéditeur. */
    private String shoppingOpenedMessage(UUID senderId) {
        return messagesResolver == null
            ? SHOPPING_OPENED_FALLBACK
            : messagesResolver.forUser(senderId).get(SHOPPING_OPENED_KEY);
    }

    /** Message d'accueil d'un fil ouvert avant l'acceptation, dans la langue de l'expéditeur. */
    private String questionsBeforeAcceptanceMessage(UUID senderId) {
        if (messagesResolver == null) {
            return QUESTIONS_BEFORE_ACCEPTANCE_FALLBACK;
        }
        return messagesResolver.forUser(senderId).get(QUESTIONS_BEFORE_ACCEPTANCE_KEY);
    }

    /**
     * 404 et non 410 : une app antérieure classe le 404 en « introuvable », juste,
     * alors qu'un 410 tomberait dans son message réseau générique.
     */
    private static YadonyBusinessException counterpartDeleted() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "conversation-counterpart-deleted", "problem.conversation-counterpart-deleted");
    }

    /**
     * Recrée le document Firestore d'une conversation s'il manque.
     *
     * <p>Les conversations nées pendant que le bean Firestore était nul n'ont
     * jamais reçu leur document parent : seule leur sous-collection
     * {@code messages} existe. La Cloud Function y lit les participants pour
     * router les non-lus, et le backend y lit l'aperçu du dernier message. Plutôt
     * qu'une migration ponctuelle, chaque conversation se répare à son prochain
     * message — la base reste la source de vérité, Firestore n'en est que le reflet.
     *
     * <p>Ne propage aucune erreur : la réparation est un bonus, jamais une
     * condition de l'envoi d'une notification.
     *
     * <p>Fil de questions (demandeur renseigné) : délègue à {@link #reconcileInquiryFirestore}, qui
     * recrée aussi le parent absent et rattrape en plus les champs du plafond.
     */
    // Pas de transaction : Firestore est interrogé à chaque message de chat, et une
    // transaction ouverte ici tenait une connexion JDBC pendant cet appel. Les deux
    // lectures d'utilisateurs ont leur propre transaction courte.
    public void ensureFirestoreDocument(ConversationEntity conv) {
        // Ligne supprimée (purge d'une INQUIRY inactive) : rien à réparer, le document a été effacé
        // exprès. Le recréer ferait revivre le fil dans Firestore sans plus jamais le purger.
        if (conv.getDeletedAt() != null) {
            return;
        }
        // Fil de questions (promu ou non) : une seule lecture du parent sert à la fois à le recréer
        // s'il manque et à rattraper kind / quotaLifted / bidId s'il diverge de la base.
        if (conv.getAskerId() != null) {
            reconcileInquiryFirestore(conv);
            return;
        }
        String firestoreId = conv.getFirestoreConversationId();
        try {
            if (firestoreService.conversationExists(firestoreId)) {
                return;
            }
            createParentDocument(conv);
        } catch (Exception e) {
            log.warn("Firestore document repair failed for {}: {}", firestoreId, e.getMessage());
        }
    }

    /**
     * Rattrapage idempotent du document parent d'un fil de questions sur la base, qui fait foi.
     *
     * <p>Création, promotion et reverrouillage n'écrivent Firestore qu'au mieux-effort : un échec y
     * est seulement journalisé. Or l'app choisit d'écrire le compteur d'après la réponse du back
     * (état base) et les règles Firestore décident d'après le parent : une divergence sur
     * {@code kind}, {@code quotaLifted} ou {@code bidId} refuserait pour de bon les messages du
     * demandeur. Le parent est donc relu ; seuls les champs qui diffèrent de la base sont réécrits
     * (aucune écriture sans écart), et un parent absent est recréé avec les champs du fil.
     *
     * <p>Appelé au retour d'un fil existant ({@link #getOrCreateInquiry}), à l'acceptation d'un fil
     * promu ({@link #createConversationForBid}) et à chaque message ({@link #ensureFirestoreDocument}).
     * Sans effet sur un fil sans demandeur ou une ligne supprimée. Ne propage aucune erreur : un
     * échec de lecture n'écrit rien (jamais pris pour un parent absent), le prochain appel réessaie.
     */
    public void reconcileInquiryFirestore(ConversationEntity conv) {
        if (conv.getAskerId() == null || conv.getDeletedAt() != null) {
            return;
        }
        String firestoreId = conv.getFirestoreConversationId();
        try {
            Optional<Map<String, Object>> parent = firestoreService.readConversation(firestoreId);
            if (parent.isEmpty()) {
                createParentDocument(conv);
                return;
            }
            Map<String, Object> drift = inquiryFieldsDrift(conv, parent.get());
            if (!drift.isEmpty()) {
                firestoreService.updateConversation(firestoreId, drift);
                log.info("Firestore inquiry fields realigned on the database for {}: {}", firestoreId, drift.keySet());
            }
        } catch (Exception e) {
            log.warn("Firestore inquiry reconciliation failed for {}: {}", firestoreId, e.getMessage());
        }
    }

    /** Champs du parent Firestore à réécrire pour refléter la base (vide : aucun écart). */
    private static Map<String, Object> inquiryFieldsDrift(ConversationEntity conv, Map<String, Object> parent) {
        Map<String, Object> drift = new java.util.HashMap<>();
        String kind = conv.getKind().name();
        if (!kind.equals(parent.get("kind"))) {
            drift.put("kind", kind);
        }
        Boolean quotaLifted = conv.isQuotaLifted();
        if (!quotaLifted.equals(parent.get("quotaLifted"))) {
            drift.put("quotaLifted", quotaLifted);
        }
        String bidId = conv.getBidId() == null ? null : conv.getBidId().toString();
        Object parentBidId = parent.get("bidId");
        if (bidId == null && parentBidId != null) {
            drift.put("bidId", com.google.cloud.firestore.FieldValue.delete());
        } else if (bidId != null && !bidId.equals(parentBidId)) {
            drift.put("bidId", bidId);
        }
        return drift;
    }

    /** Recrée le document parent d'après la base (participants, champs du fil de questions, bid). */
    private void createParentDocument(ConversationEntity conv) {
        String firestoreId = conv.getFirestoreConversationId();
        UserEntity sender   = userRepository.findById(conv.participantAId()).orElse(null);
        UserEntity traveler = userRepository.findById(conv.getTravelerId()).orElse(null);
        if (sender == null || traveler == null) {
            log.warn("Firestore document repair skipped for {} — participant missing", firestoreId);
            return;
        }

        Map<String, Object> data = new java.util.HashMap<>();
        // Conversation destinataire fermée : le destinataire révoqué ne doit pas
        // retrouver son accès Firestore par une réparation (cf. revoke).
        if (conv.isRecipientConversation() && conv.isClosed()) {
            data.put("senderId", null);
            data.put("revokedRecipientId", sender.getFirebaseUid());
        } else {
            data.put("senderId", sender.getFirebaseUid());
        }
        data.put("travelerId", traveler.getFirebaseUid());
        if (conv.getAskerId() != null) {
            // Fil de questions : sans ces champs, les règles Firestore le traiteraient comme
            // une conversation ordinaire (plafond de 10 messages perdu).
            data.put("kind", conv.getKind().name());
            data.put("askerId", sender.getFirebaseUid());
            data.put("quotaLifted", conv.isQuotaLifted());
            if (conv.getAnnouncementId() != null) {
                data.put("announcementId", conv.getAnnouncementId().toString());
            }
        } else if (conv.isRecipientConversation()) {
            data.put("kind", ConversationKind.RECIPIENT_TRAVELER.name());
        }
        data.put("senderName",   fullName(sender));
        data.put("travelerName", fullName(traveler));
        data.put("createdAt", conv.getCreatedAt() != null ? conv.getCreatedAt().toString() : Instant.now().toString());
        if (conv.getBidId() != null) {
            data.put("bidId", conv.getBidId().toString());
        }

        firestoreService.createConversation(firestoreId, data);
        log.info("Firestore document repaired for conversation {}", firestoreId);
    }

    @Transactional
    public void deleteConversation(UUID conversationId, UUID requestingUserId) {
        ConversationEntity conv = conversationRepository
            .findByIdAndParticipant(conversationId, requestingUserId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied"));

        conv.deleteForUser(requestingUserId);

        // Les deux parties ont supprimé → purge définitive
        if (conv.getSenderDeletedAt() != null && conv.getTravelerDeletedAt() != null) {
            // Photos (FLUTTER-B4) : purge immédiate des objets R2, sauf litige ou
            // signalement ouvert — elles suivent alors l'échéance normale.
            try {
                imageRetention.purgeConversation(conv, requestingUserId);
            } catch (Exception e) {
                log.warn("Purge des photos en échec pour {}: {}", conversationId, e.getMessage());
            }
            conversationRepository.delete(conv);
            auditService.log("conversation", conversationId, "CONVERSATION_PURGED", requestingUserId,
                Map.of("firestoreId", conv.getFirestoreConversationId()));
            try {
                firestoreService.purgeConversation(conv.getFirestoreConversationId());
            } catch (Exception e) {
                log.warn("Firestore purgeConversation failed for {}: {}", conversationId, e.getMessage());
            }
            return;
        }

        conversationRepository.save(conv);
        auditService.log("conversation", conversationId, "CONVERSATION_DELETED", requestingUserId,
            Map.of("firestoreId", conv.getFirestoreConversationId()));

        try {
            firestoreService.markConversationDeleted(conv.getFirestoreConversationId());
        } catch (Exception e) {
            log.warn("Firestore markConversationDeleted failed for {}: {}", conversationId, e.getMessage());
        }
    }

    @Transactional
    public void archiveConversation(UUID conversationId, UUID requestingUserId) {
        ConversationEntity conv = conversationRepository
            .findByIdAndParticipantIgnoreArchived(conversationId, requestingUserId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied"));
        conv.archiveForUser(requestingUserId);
        conversationRepository.save(conv);
        auditService.log("conversation", conversationId, "CONVERSATION_ARCHIVED", requestingUserId, Map.of());
    }

    @Transactional
    public void unarchiveConversation(UUID conversationId, UUID requestingUserId) {
        ConversationEntity conv = conversationRepository
            .findByIdAndParticipantIgnoreArchived(conversationId, requestingUserId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied"));
        if (!conv.isArchivedByUser(requestingUserId)) {
            return;
        }
        conv.unarchiveForUser(requestingUserId);
        conversationRepository.save(conv);
        auditService.log("conversation", conversationId, "CONVERSATION_UNARCHIVED", requestingUserId, Map.of());
    }

    /**
     * Sourdine (FLUTTER-CM) : coupe les push des nouveaux messages de ce fil pour l'appelant
     * seul. Idempotent : un second appel ne réécrit rien et ne journalise rien. Participant
     * uniquement, archivé compris (on peut mettre en sourdine un fil archivé), sinon 403.
     */
    @Transactional
    public void muteNotifications(UUID conversationId, UUID requestingUserId) {
        ConversationEntity conv = conversationRepository
            .findByIdAndParticipantIgnoreArchived(conversationId, requestingUserId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied"));
        if (conv.isNotificationsMutedBy(requestingUserId)) {
            return;
        }
        conv.muteNotificationsForUser(requestingUserId);
        conversationRepository.save(conv);
        auditService.log("conversation", conversationId, "CONVERSATION_NOTIFICATIONS_MUTED", requestingUserId, Map.of());
    }

    /** Réactive les push de ce fil pour l'appelant. Idempotent, participant uniquement. */
    @Transactional
    public void unmuteNotifications(UUID conversationId, UUID requestingUserId) {
        ConversationEntity conv = conversationRepository
            .findByIdAndParticipantIgnoreArchived(conversationId, requestingUserId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Conversation not found or access denied"));
        if (!conv.isNotificationsMutedBy(requestingUserId)) {
            return;
        }
        conv.unmuteNotificationsForUser(requestingUserId);
        conversationRepository.save(conv);
        auditService.log("conversation", conversationId, "CONVERSATION_NOTIFICATIONS_UNMUTED", requestingUserId, Map.of());
    }

    /**
     * Garde d'envoi d'un message : lève un 404 si la contrepartie du fil est masquée
     * pour {@code actorId}.
     *
     * <p>Posée ici et non seulement dans le contrôleur, pour que tout chemin qui poste
     * dans une conversation (aperçu du dernier message, envoi d'image) passe par la même
     * règle. Elle reste ouverte tant qu'une transaction lie les deux comptes : un colis
     * en cours d'acheminement continue de se coordonner malgré le blocage.
     */
    @Transactional(readOnly = true)
    public void assertMessagingAllowed(ConversationEntity conv, UUID actorId) {
        blockVisibility.assertVisible(actorId, otherUserId(conv, actorId));
    }

    public List<ConversationResponse> getArchivedConversations(UUID userId) {
        // Liste non paginée : le filtrage en mémoire suffit et évite une requête dédiée.
        // La liste active, elle, est paginée et doit filtrer en base (cf.
        // ConversationRepository#findByParticipantExcludingHidden) sous peine de fausser
        // le nombre total de pages.
        java.util.Set<UUID> hidden = blockVisibility.hiddenUserIdsFor(userId);
        List<ConversationEntity> archived = conversationRepository
            .findArchivedByParticipant(userId, Pageable.unpaged())
            .getContent()
            .stream()
            .filter(c -> !hidden.contains(otherUserId(c, userId)))
            .toList();
        Map<String, Map<String, Object>> meta = fetchConversationMeta(
            archived.stream().map(ConversationEntity::getFirestoreConversationId).toList());
        return archived.stream()
            .map(c -> toResponse(c, userId, meta))
            .toList();
    }

    public void updateLastMessage(String firestoreConversationId, String preview) {
        firestoreService.updateLastMessage(firestoreConversationId, preview, Instant.now().toString());
    }

    /**
     * Batch-fetch Firestore lastMessageAt/lastMessagePreview pour une liste de
     * conversations (un seul getAll) — à utiliser avant un {@code page.map(...)}
     * pour éviter un aller-retour Firestore par conversation.
     */
    public Map<String, Map<String, Object>> fetchConversationMeta(List<String> firestoreConversationIds) {
        return firestoreService.getConversationMeta(firestoreConversationIds);
    }

    /** Convenience : fait son propre aller-retour Firestore pour une conversation seule. */
    public ConversationResponse toResponse(ConversationEntity conv, UUID currentUserId) {
        Map<String, Object> meta = firestoreService
            .getConversationMeta(List.of(conv.getFirestoreConversationId()))
            .get(conv.getFirestoreConversationId());
        return buildResponse(conv, currentUserId, meta, false);
    }

    /** Variante batch : réutilise une map déjà chargée (cf. {@link #fetchConversationMeta}). */
    public ConversationResponse toResponse(ConversationEntity conv, UUID currentUserId,
                                            Map<String, Map<String, Object>> metaByFirestoreId) {
        Map<String, Object> meta = metaByFirestoreId.get(conv.getFirestoreConversationId());
        return buildResponse(conv, currentUserId, meta, false);
    }

    /**
     * Réponses d'une page de la liste des conversations, en une seule transaction.
     *
     * <p>Chaque réponse lit l'interlocuteur, le colis et le trajet, et les fils d'une
     * commande en cours relisent aussi la conversation, le colis et l'utilisateur pour le
     * bouton d'appel et les photos. Fil par fil et hors transaction, une page de 20
     * coûtait de 60 à plus de 200 requêtes, chacune empruntant sa propre connexion : sous
     * charge, ces emprunts faisaient la queue et la liste montait à 15 s (test k6 du
     * 08/10/2026, 200 utilisateurs). Les entités de la page sont donc chargées par lot
     * d'abord : les {@code findById} qui suivent, ici comme dans
     * {@link com.yadony.api.calls.CallEligibilityService} et {@link ConversationMediaPolicy},
     * les trouvent dans le contexte de persistance sans requête SQL.
     *
     * <p>Firestore est lu avant, par l'appelant : aucune connexion n'est tenue pendant cet
     * appel réseau.
     *
     * <p>Contrat : {@code page} ne contient que des fils dont la contrepartie est visible
     * (liste déjà filtrée par {@code hiddenUserIdsFor}). Le blocage étant symétrique, les
     * contrôles d'appel et de photos ne le relisent pas fil par fil.
     */
    @Transactional(readOnly = true)
    public List<ConversationResponse> toResponses(List<ConversationEntity> page, UUID currentUserId,
                                                  Map<String, Map<String, Object>> metaByFirestoreId) {
        prefetch(page, currentUserId);
        return page.stream()
            .map(c -> buildResponse(c, currentUserId, metaByFirestoreId.get(c.getFirestoreConversationId()), true))
            .toList();
    }

    private void prefetch(List<ConversationEntity> page, UUID currentUserId) {
        if (page.isEmpty()) {
            return;
        }
        conversationRepository.findAllById(page.stream().map(ConversationEntity::getId).toList());
        java.util.Set<UUID> userIds = new java.util.HashSet<>();
        userIds.add(currentUserId);
        page.forEach(c -> userIds.add(otherUserId(c, currentUserId)));
        userRepository.findAllById(userIds);
        List<UUID> bidIds = page.stream().map(ConversationEntity::getBidId)
            .filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Set<UUID> announcementIds = new java.util.HashSet<>();
        if (!bidIds.isEmpty()) {
            bidRepository.findAllById(bidIds).stream()
                .map(BidEntity::getAnnouncementId).filter(java.util.Objects::nonNull)
                .forEach(announcementIds::add);
        }
        page.stream().map(ConversationEntity::getAnnouncementId).filter(java.util.Objects::nonNull)
            .forEach(announcementIds::add);
        if (!announcementIds.isEmpty()) {
            announcementRepository.findAllById(announcementIds);
        }
    }

    /** Interlocuteur de la conversation, déduit de l'entité sans requête. */
    private static UUID otherUserId(ConversationEntity conv, UUID currentUserId) {
        return conv.participantAId().equals(currentUserId) ? conv.getTravelerId() : conv.participantAId();
    }

    private ConversationResponse buildResponse(ConversationEntity conv, UUID currentUserId,
                                                Map<String, Object> meta, boolean visibilityChecked) {
        UUID otherUserId = otherUserId(conv, currentUserId);

        UserEntity other = userRepository.findById(otherUserId).orElse(null);
        // Participant A = expéditeur ou destinataire selon le type (cf. ConversationEntity).
        String role = otherUserId.equals(conv.getTravelerId()) ? "Voyageur"
                : conv.isRecipientConversation() ? "Destinataire" : "Expéditeur";

        String tripOrigin      = null;
        String tripDestination = null;
        String tripDate        = null;
        Double tripWeightKg    = null;
        String bidStatus       = null;
        String tripTransportMode = null;
        boolean revealPhone    = false;

        Optional<BidEntity> bidOpt = conv.getBidId() == null ? Optional.empty() : bidRepository.findById(conv.getBidId());
        if (bidOpt.isPresent()) {
            BidEntity bid = bidOpt.get();
            tripWeightKg = bid.getWeightKg() != null ? bid.getWeightKg().doubleValue() : null;
            bidStatus    = mapBidStatus(bid.getStatus());
            // Téléphone révélé seulement quand le deal est actif (même règle que
            // BidService), et jamais si l'intéressé a masqué son numéro dans ses
            // réglages de confidentialité — le chat reste alors son seul canal.
            // Conversation destinataire : jamais de téléphone (le contact passe par le chat
            // et par les canaux du lot 3B, qui ont leurs propres règles).
            // Retour d'un colis annulé après remise : le numéro reste communicable (FLUTTER-FM).
            revealPhone  = !conv.isRecipientConversation()
                    && com.yadony.api.matching.ContactWindow.phoneVisible(bid,
                            java.time.LocalDateTime.now(java.time.ZoneOffset.UTC))
                    && other != null && !other.isHidePhoneNumber();

        }

        // Aperçu du trajet : annonce du bid, ou annonce visée par une conversation de questions
        // (sans bid). Une conversation promue garde les deux, le bid fait foi.
        UUID tripAnnouncementId = bidOpt.map(BidEntity::getAnnouncementId).orElse(conv.getAnnouncementId());
        if (tripAnnouncementId != null) {
            Optional<AnnouncementEntity> annOpt = announcementRepository.findById(tripAnnouncementId);
            if (annOpt.isPresent()) {
                AnnouncementEntity ann = annOpt.get();
                tripOrigin      = ann.getDepartureCity();
                tripDestination = ann.getArrivalCity();
                tripDate        = ann.getDepartureDate() != null ? ann.getDepartureDate().toString() : null;
                tripTransportMode = ann.getTransportMode() != null ? ann.getTransportMode().name() : null;
            }
        }

        ParticipantDTO otherParticipant = buildParticipant(otherUserId, other, revealPhone, role);

        String lastMessagePreview = meta != null ? (String) meta.get("lastMessagePreview") : null;

        ConversationResponse response = new ConversationResponse(
            conv.getId(),
            conv.getBidId(),
            conv.getFirestoreConversationId(),
            otherParticipant,
            lastMessagePreview,
            parseLastMessageAt(meta, conv.getUpdatedAt()),
            false,  // hasUnread — determined client-side via Firestore
            tripOrigin,
            tripDestination,
            tripDate,
            tripWeightKg,
            bidStatus,
            conv.isReadOnlyFor(currentUserId) || isClosedBySenderNoShow(conv, bidOpt.orElse(null))
                    || isClosedByNeverAccepted(conv, bidOpt.orElse(null)),
            conv.isDeletedByUser(currentUserId),
            conv.getKind() != null ? conv.getKind().name() : ConversationKind.SENDER_TRAVELER.name(),
            !conv.isRecipientConversation() ? null
                    : currentUserId.equals(conv.getTravelerId()) ? "TRAVELER" : "RECIPIENT",
            callAvailable(conv, currentUserId, bidOpt.orElse(null), visibilityChecked),
            conv.isNotificationsMutedBy(currentUserId),
            mediaAllowed(conv, currentUserId, bidOpt.orElse(null), visibilityChecked)
        );
        // État du colis pour le badge de la liste (FLUTTER-EZ) : lu sur le bid déjà chargé
        // ci-dessus, aucune requête de plus par conversation.
        LocalDateTime deliveredAt = bidOpt.filter(b -> b.getStatus() == BidStatus.COMPLETED)
            .map(b -> b.getDeliveredAt() != null ? b.getDeliveredAt() : b.getUpdatedAt())
            .orElse(null);
        return response.withParcelState(
            bidOpt.map(BidEntity::getStatus).map(BidStatus::name).orElse(null),
            bidOpt.map(ConversationService::isReturnPending).orElse(false))
            .withMessageRetention(
                deliveredAt,
                deliveredAt == null ? null : deliveredAt.plusDays(messagePurgeAfterDays),
                conv.isMessagesPurged())
            .withTripTransportMode(tripTransportMode)
            .withParcel(voiceAllowed(conv, currentUserId, bidOpt.orElse(null), visibilityChecked),
                bidOpt.map(BidEntity::getParcelKind).map(Enum::name).orElse(null))
            .withInquiry(conv.getAnnouncementId(),
                conv.isInquiry() && !conv.isQuotaLifted() ? InquiryPolicy.MESSAGE_LIMIT : null,
                conv.isQuotaLifted());
    }

    /**
     * Retour à l'expéditeur en cours : une annulation après remise a posé un délai de retour
     * et le voyageur n'a pas encore rendu le colis (code de retour non saisi).
     */
    static boolean isReturnPending(BidEntity bid) {
        return bid.getReturnDeadline() != null && bid.getReturnedAt() == null;
    }

    /**
     * Photos permises maintenant (FLUTTER-B4, {@link ConversationMediaPolicy}). Comme
     * l'appel : un échec de calcul masque la fonction, il ne casse jamais l'affichage.
     */
    private boolean mediaAllowed(ConversationEntity conv, UUID currentUserId, BidEntity bid,
                                 boolean visibilityChecked) {
        if (!isContactCandidate(conv, bid)) {
            return false;
        }
        try {
            return mediaPolicy.check(conv, currentUserId, bid, null, visibilityChecked).isEmpty();
        } catch (Exception e) {
            log.warn("mediaAllowed indisponible pour {} : {}", conv.getId(), e.toString());
            return false;
        }
    }

    /** Vocaux permis maintenant : même garde-fou que les photos, règle {@link ConversationMediaPolicy#checkVoice}. */
    private boolean voiceAllowed(ConversationEntity conv, UUID currentUserId, BidEntity bid,
                                 boolean visibilityChecked) {
        if (!isContactCandidate(conv, bid)) {
            return false;
        }
        try {
            return mediaPolicy.checkVoice(conv, currentUserId, bid, null, visibilityChecked).isEmpty();
        } catch (Exception e) {
            log.warn("voiceAllowed indisponible pour {} : {}", conv.getId(), e.toString());
            return false;
        }
    }

    /** Le bouton d'appel ne doit jamais casser l'affichage d'une conversation : en cas d'échec, pas de bouton. */
    private boolean callAvailable(ConversationEntity conv, UUID currentUserId, BidEntity bid,
                                  boolean visibilityChecked) {
        // Filtre sans requête : la règle complète (plusieurs lectures) ne tourne que pour une commande
        // en cours dans une conversation active, soit une poignée de fils par liste.
        // Question avant réservation : pas de bid, l'appel dépend de la seule règle de CallEligibilityService.
        boolean inquiryWithoutBid = conv.isInquiry() && conv.getBidId() == null;
        if ((!inquiryWithoutBid && !isContactCandidate(conv, bid)) || conv.isClosed()
                || conv.isDeletedByUser(currentUserId) || conv.isArchivedByUser(currentUserId)) {
            return false;
        }
        try {
            return visibilityChecked
                    ? callAvailability.canCall(currentUserId, conv.getId(), true)
                    : callAvailability.canCall(currentUserId, conv.getId());
        } catch (Exception e) {
            log.warn("callAvailable indisponible pour {} : {}", conv.getId(), e.toString());
            return false;
        }
    }

    /**
     * Absence de l'expéditeur confirmée (FLUTTER-QQ) : la conversation expéditeur ↔ voyageur du
     * colis passe en lecture seule pour les deux. Lu sur le bid, source de vérité ; le miroir
     * Firestore ({@code readOnlyAt}) est posé par {@link SenderNoShowConversationListener}.
     * La conversation destinataire n'est pas concernée.
     */
    static boolean isClosedBySenderNoShow(ConversationEntity conv, BidEntity bid) {
        return !conv.isRecipientConversation()
                && com.yadony.api.matching.ContactWindow.isClosedBySenderNoShow(bid);
    }

    /**
     * Pré-filtre sans requête de l'appel et des photos : commande en cours, retour d'un colis
     * annulé après sa remise (FLUTTER-FM), commande annulée depuis moins de 48 h (FLUTTER-P1)
     * ou négociation d'un achat en ligne (et son accord en attente de règlement), ces trois derniers pour l'expéditeur et le voyageur seulement. La règle complète
     * reste à {@code calls/} et à {@link ConversationMediaPolicy}.
     */
    private static boolean isContactCandidate(ConversationEntity conv, BidEntity bid) {
        if (bid == null || bid.getStatus() == null) return false;
        if (CALL_CANDIDATE_STATUSES.contains(bid.getStatus())) return true;
        if (conv.isRecipientConversation()) return false;
        // Négociation d'un achat en ligne (shopping lot 3) : photos seulement, vocaux et appels attendent le paiement.
        if (com.yadony.api.matching.ContactWindow.isShoppingNegotiation(bid)) return true;
        // Accord de cette négociation en attente de règlement : la fenêtre ne se referme pas avant ACCEPTED.
        if (com.yadony.api.matching.ContactWindow.isShoppingAgreementAwaitingPayment(bid)) return true;
        java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
        // Retour d'un colis annulé après remise (FLUTTER-FM), ou commande en cours annulée
        // depuis moins de 48 h (FLUTTER-P1).
        return com.yadony.api.matching.ContactWindow.isReturnInProgress(bid, now)
                || com.yadony.api.matching.ContactWindow.isRecentlyCancelled(bid, now);
    }

    /**
     * Trie les conversations par dernier message, la plus récente en tête.
     *
     * <p>Même instant que celui affiché par la liste ({@code lastMessageAt} Firestore,
     * repli sur {@code updated_at}) ; à égalité, l'identifiant départage pour que deux
     * appels successifs rendent le même ordre et que la pagination reste stable.
     */
    static List<ConversationEntity> sortByLastActivity(List<ConversationEntity> conversations,
                                                       Map<String, Map<String, Object>> metaByFirestoreId) {
        java.util.Comparator<ConversationEntity> byActivity = java.util.Comparator.comparing(
                (ConversationEntity c) -> parseLastMessageAt(
                        metaByFirestoreId.get(c.getFirestoreConversationId()), c.getUpdatedAt()),
                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()));
        return conversations.stream()
                .sorted(byActivity.thenComparing(ConversationEntity::getId,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .toList();
    }

    /**
     * lastMessageAt vit dans Firestore (Instant ISO-8601, ex. "2026-07-14T17:03:56.739Z").
     * Retombe sur updated_at Postgres si Firestore est désactivé, la conversation
     * n'a jamais reçu de message, ou le champ est absent/mal formé.
     */
    private static java.time.LocalDateTime parseLastMessageAt(Map<String, Object> meta,
                                                               java.time.LocalDateTime fallback) {
        if (meta == null) {
            return fallback;
        }
        Object raw = meta.get("lastMessageAt");
        if (raw == null) {
            return fallback;
        }
        try {
            return java.time.Instant.parse(raw.toString())
                .atZone(java.time.ZoneOffset.UTC)
                .toLocalDateTime();
        } catch (Exception e) {
            return fallback;
        }
    }

    private ParticipantDTO buildParticipant(UUID userId, UserEntity user, boolean revealPhone, String role) {
        if (user == null) {
            return new ParticipantDTO(userId.toString(), "Utilisateur inconnu", null, false, role, false, false);
        }
        // publicDisplayName() : la concaténation rendait « Utilisateur » pour tout compte
        // sans prénom, si bien que deux interlocuteurs distincts portaient le même nom.
        String name = user.publicDisplayName();
        // Aucun numéro ici : le client reçoit un booléen et demande le numéro au tap
        // (GET /bids/{bidId}/contact). Aucune lecture Firebase au rendu d'une liste.
        boolean kyc = user.getKycStatus() == com.yadony.api.auth.KycStatus.VERIFIED;
        return new ParticipantDTO(userId.toString(), name,
                storageService.avatarUrl(user.getAvatarUrl()), revealPhone, role, kyc, user.isGpPro());
    }

    private String mapBidStatus(BidStatus status) {
        if (status == null) return null;
        return switch (status) {
            case ACCEPTED -> "BID_ACCEPTED";
            // Colis remis puis en route : le fil reste « En cours » côté app. Sans
            // valeur, il sortait de ce filtre dès la remise, au moment où l'on se
            // parle le plus. Un client plus ancien ignore ce code (bandeau masqué).
            case HANDED_OVER, IN_TRANSIT -> "IN_TRANSIT";
            case ARRIVED -> "TRIP_ARRIVED";
            case COMPLETED -> "DELIVERY_CONFIRMED";
            case CANCELLED, NO_SHOW, PARCEL_REFUSED -> "TRIP_CANCELLED";
            default -> null;
        };
    }

    /**
     * Délègue à {@link UserEntity#publicDisplayName()}.
     *
     * <p>Rendait auparavant la chaîne vide pour un compte sans prénom : l'en-tête de
     * conversation n'affichait alors aucun nom du tout.
     */
    private String fullName(UserEntity u) {
        return u.publicDisplayName();
    }
}
