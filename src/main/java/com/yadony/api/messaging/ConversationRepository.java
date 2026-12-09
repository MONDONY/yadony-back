package com.yadony.api.messaging;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface ConversationRepository extends JpaRepository<ConversationEntity, UUID> {

    // ── Visibilité selon le type ────────────────────────────────────────────
    //
    // Toutes les requêtes « participant » ci-dessous testent le côté A par
    // « c.senderId = :userId AND c.closedAt IS NULL » : une conversation destinataire
    // fermée (V283) disparaît pour l'ancien destinataire, que porte sender_id, et reste
    // visible du voyageur en lecture seule. closed_at n'est jamais renseigné sur une
    // conversation SENDER_TRAVELER : leur comportement est inchangé.
    //
    // Les requêtes « par bid » ne visent que SENDER_TRAVELER : la conversation
    // destinataire a ses propres méthodes (RecipientConversationService).
    //
    // L'entité n'a pas de @Where (l'UPDATE releaseInquiryReservation doit retrouver une ligne
    // supprimée) : les requêtes « participant » testent donc elles-mêmes « c.deletedAt IS NULL ».
    // Seule la purge des INQUIRY inactives pose deleted_at (InquiryInactivityScheduler) ; une
    // ligne purgée ne doit plus apparaître nulle part pour les participants. À ne pas confondre
    // avec sender_deleted_at / traveler_deleted_at (suppression d'un seul côté), que les variantes
    // « IgnoreDeleted » ignorent volontairement.

    /** Conversation expéditeur ↔ voyageur du bid (jamais la conversation destinataire). */
    @Query("SELECT c FROM ConversationEntity c WHERE c.bidId = :bidId AND c.kind = com.yadony.api.messaging.ConversationKind.SENDER_TRAVELER")
    Optional<ConversationEntity> findByBidId(@Param("bidId") UUID bidId);

    /** Conversations destinataire encore ouvertes du bid (au plus une en régime normal). */
    @Query("SELECT c FROM ConversationEntity c WHERE c.bidId = :bidId " +
           "AND c.kind = com.yadony.api.messaging.ConversationKind.RECIPIENT_TRAVELER AND c.closedAt IS NULL")
    java.util.List<ConversationEntity> findOpenRecipientConversations(@Param("bidId") UUID bidId);

    /** Nombre de conversations destinataire (ouvertes ou fermées) du bid : sert à l'id Firestore. */
    @Query("SELECT COUNT(c) FROM ConversationEntity c WHERE c.bidId = :bidId " +
           "AND c.kind = com.yadony.api.messaging.ConversationKind.RECIPIENT_TRAVELER")
    long countRecipientConversations(@Param("bidId") UUID bidId);

    /**
     * Conversation destinataire fermée dont {@code userId} était le destinataire : sert à lui
     * répondre 404 (et non 403) quand il tente de la rouvrir.
     */
    @Query("SELECT COUNT(c) > 0 FROM ConversationEntity c WHERE c.id = :id AND c.senderId = :userId " +
           "AND c.kind = com.yadony.api.messaging.ConversationKind.RECIPIENT_TRAVELER AND c.closedAt IS NOT NULL")
    boolean existsRevokedForRecipient(@Param("id") UUID id, @Param("userId") UUID userId);

    /**
     * Conversation ouverte du couple (demandeur, annonce), tous types (INQUIRY ou déjà promue en
     * SENDER_TRAVELER) ; ni supprimée ni fermée. Sert à ne jamais en créer une seconde.
     */
    @Query("SELECT c FROM ConversationEntity c WHERE c.askerId = :askerId AND c.announcementId = :announcementId " +
           "AND c.closedAt IS NULL AND c.deletedAt IS NULL")
    Optional<ConversationEntity> findByAskerAndAnnouncement(@Param("askerId") UUID askerId,
                                                            @Param("announcementId") UUID announcementId);

    /**
     * Question sans trajet ouverte du couple (demandeur, voyageur) : INQUIRY sans annonce, ni
     * supprimée ni fermée. Une question promue reçoit son annonce et n'est plus rendue ici.
     */
    @Query("SELECT c FROM ConversationEntity c WHERE c.askerId = :askerId AND c.travelerId = :travelerId " +
           "AND c.announcementId IS NULL AND c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY " +
           "AND c.closedAt IS NULL AND c.deletedAt IS NULL")
    Optional<ConversationEntity> findOpenTravelerInquiry(@Param("askerId") UUID askerId,
                                                         @Param("travelerId") UUID travelerId);

    /**
     * Ligne de l'identifiant Firestore, supprimée ({@code deleted_at}) comprise : le notify doit la
     * voir pour répondre 200 sans rien réparer, et le choix d'un identifiant destinataire libre
     * doit compter toutes les lignes (l'unicité en base les couvre toutes). Tout appelant qui
     * expose la conversation teste lui-même {@code getDeletedAt()}.
     */
    Optional<ConversationEntity> findByFirestoreConversationId(String firestoreConversationId);

    /** Toutes les conversations d'un bid, tous types et fermées comprises (rétention des photos). */
    java.util.List<ConversationEntity> findAllByBidId(UUID bidId);

    /**
     * Le voyageur vient d'écrire dans la conversation (V301). Écriture ciblée : la colonne
     * n'est jamais réécrite par le flush d'une entité chargée avant.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.travelerLastMessageAt = :at WHERE c.id = :id")
    int markTravelerMessaged(@Param("id") UUID id, @Param("at") java.time.LocalDateTime at);

    /**
     * Message d'une conversation INQUIRY : date la dernière activité. Écriture ciblée (comme
     * {@link #markTravelerMessaged}) pour ne pas réécrire une entité lue plus tôt.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.lastActivityAt = :at WHERE c.id = :id")
    int markInquiryActivity(@Param("id") UUID id, @Param("at") java.time.LocalDateTime at);

    /**
     * Premier message du demandeur d'une INQUIRY : rend le fil visible du créateur. Idempotent,
     * la date n'est posée que si elle est encore nulle.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.inquiryFirstMessageAt = :at " +
           "WHERE c.id = :id AND c.inquiryFirstMessageAt IS NULL")
    int markInquiryFirstMessage(@Param("id") UUID id, @Param("at") java.time.LocalDateTime at);

    /**
     * Le voyageur a écrit au moins une fois depuis {@code since} dans une conversation du bid
     * (expéditeur ou destinataire, ouverte ou fermée) : preuve de tentative de contact.
     */
    @Query("SELECT COUNT(c) > 0 FROM ConversationEntity c WHERE c.bidId = :bidId " +
           "AND c.travelerLastMessageAt IS NOT NULL AND c.travelerLastMessageAt >= :since")
    boolean existsTravelerMessageSince(@Param("bidId") UUID bidId, @Param("since") java.time.LocalDateTime since);

    // Active conversations: not deleted AND not archived by the requesting user. Une conversation
    // vidée 3 jours après la livraison (messagesPurgedAt) quitte toutes les listes, comme le compteur.
    @Query("SELECT c FROM ConversationEntity c WHERE " +
           "c.deletedAt IS NULL AND c.messagesPurgedAt IS NULL AND (" +
           "(c.senderId = :userId AND c.closedAt IS NULL AND c.senderDeletedAt IS NULL AND c.senderArchivedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerDeletedAt IS NULL AND c.travelerArchivedAt IS NULL))" +
           " AND NOT (c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY AND c.travelerId = :userId AND c.inquiryFirstMessageAt IS NULL)")
    Page<ConversationEntity> findByParticipant(@Param("userId") UUID userId, Pageable pageable);

    /**
     * Même liste que {@link #findByParticipant}, amputée des fils dont la contrepartie est
     * masquée (blocage sans transaction en cours).
     *
     * <p>Le filtrage est en base et non après pagination : retirer des lignes d'une page
     * déjà constituée rendrait des pages courtes et un total faux. Les deux colonnes sont
     * testées car {@code hiddenIds} ne contient jamais l'appelant lui-même, personne ne
     * pouvant se bloquer soi-même.
     *
     * <p>À n'appeler qu'avec une collection non vide : un {@code NOT IN ()} vide n'a pas
     * de sens en JPQL. Sinon, {@link #findByParticipant}.
     */
    @Query("SELECT c FROM ConversationEntity c WHERE " +
           "c.deletedAt IS NULL AND c.messagesPurgedAt IS NULL AND " +
           "((c.senderId = :userId AND c.closedAt IS NULL AND c.senderDeletedAt IS NULL AND c.senderArchivedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerDeletedAt IS NULL AND c.travelerArchivedAt IS NULL)) " +
           "AND c.senderId NOT IN :hiddenIds AND c.travelerId NOT IN :hiddenIds" +
           " AND NOT (c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY AND c.travelerId = :userId AND c.inquiryFirstMessageAt IS NULL)")
    Page<ConversationEntity> findByParticipantExcludingHidden(@Param("userId") UUID userId,
                                                              @Param("hiddenIds") Collection<UUID> hiddenIds,
                                                              Pageable pageable);

    // Archived conversations: archived but not deleted
    @Query("SELECT c FROM ConversationEntity c WHERE " +
           "c.deletedAt IS NULL AND c.messagesPurgedAt IS NULL AND (" +
           "(c.senderId = :userId AND c.closedAt IS NULL AND c.senderArchivedAt IS NOT NULL AND c.senderDeletedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerArchivedAt IS NOT NULL AND c.travelerDeletedAt IS NULL))" +
           " AND NOT (c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY AND c.travelerId = :userId AND c.inquiryFirstMessageAt IS NULL)")
    Page<ConversationEntity> findArchivedByParticipant(@Param("userId") UUID userId, Pageable pageable);

    @Query("SELECT c FROM ConversationEntity c WHERE c.id = :id AND c.deletedAt IS NULL AND (" +
           "(c.senderId = :userId AND c.closedAt IS NULL AND c.senderDeletedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerDeletedAt IS NULL))")
    Optional<ConversationEntity> findByIdAndParticipant(@Param("id") UUID id, @Param("userId") UUID userId);

    @Query("SELECT c FROM ConversationEntity c WHERE c.bidId = :bidId AND c.kind = com.yadony.api.messaging.ConversationKind.SENDER_TRAVELER AND (" +
           "(c.senderId = :userId AND c.closedAt IS NULL AND c.senderDeletedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerDeletedAt IS NULL))")
    Optional<ConversationEntity> findByBidIdAndParticipant(
            @Param("bidId") UUID bidId, @Param("userId") UUID userId);

    // For archive/unarchive ops — visible to user (not deleted), ignores archive status
    @Query("SELECT c FROM ConversationEntity c WHERE c.id = :id AND c.deletedAt IS NULL AND " +
           "((c.senderId = :userId AND c.closedAt IS NULL AND c.senderDeletedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerDeletedAt IS NULL))")
    Optional<ConversationEntity> findByIdAndParticipantIgnoreArchived(
            @Param("id") UUID id, @Param("userId") UUID userId);

    // Ignore-deleted variants — used for restore flows (bypass per-user visibility filter :
    // sender/traveler_deleted_at). Une ligne purgée (deleted_at) reste exclue.
    @Query("SELECT c FROM ConversationEntity c WHERE c.id = :id AND c.deletedAt IS NULL " +
           "AND ((c.senderId = :userId AND c.closedAt IS NULL) OR c.travelerId = :userId)")
    Optional<ConversationEntity> findByIdAndParticipantIgnoreDeleted(
            @Param("id") UUID id, @Param("userId") UUID userId);

    @Query("SELECT c FROM ConversationEntity c WHERE c.bidId = :bidId AND c.kind = com.yadony.api.messaging.ConversationKind.SENDER_TRAVELER AND ((c.senderId = :userId AND c.closedAt IS NULL) OR c.travelerId = :userId)")
    Optional<ConversationEntity> findByBidIdAndParticipantIgnoreDeleted(
            @Param("bidId") UUID bidId, @Param("userId") UUID userId);

    /**
     * Conversations qu'un participant voit encore : ni supprimées ni archivées de son côté.
     * Pendant compté de {@link #findByParticipant} — même clause, sans pagination.
     */
    @Query("SELECT COUNT(c) FROM ConversationEntity c WHERE " +
           "c.deletedAt IS NULL AND c.messagesPurgedAt IS NULL AND (" +
           "(c.senderId = :userId AND c.closedAt IS NULL AND c.senderDeletedAt IS NULL AND c.senderArchivedAt IS NULL) OR " +
           "(c.travelerId = :userId AND c.travelerDeletedAt IS NULL AND c.travelerArchivedAt IS NULL))" +
           " AND NOT (c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY AND c.travelerId = :userId AND c.inquiryFirstMessageAt IS NULL)")
    long countActiveByParticipant(@Param("userId") UUID userId);

    /**
     * Conversations dont les messages sont à purger : colis livré (bid COMPLETED) depuis la date
     * limite, livraison approchée par la dernière mise à jour du bid quand elle manque.
     */
    @Query("SELECT c FROM ConversationEntity c, com.yadony.api.matching.BidEntity b " +
           "WHERE b.id = c.bidId AND c.messagesPurgedAt IS NULL " +
           "AND b.status = com.yadony.api.matching.BidStatus.COMPLETED " +
           "AND COALESCE(b.deliveredAt, b.updatedAt) <= :deliveredBefore")
    java.util.List<ConversationEntity> findMessagesToPurge(
            @Param("deliveredBefore") java.time.LocalDateTime deliveredBefore);

    /**
     * Conversations INQUIRY inactives : dernière activité (à défaut la création) antérieure à la
     * date limite. Fermées ou non : une conversation fermée inactive est aussi à effacer. Une
     * conversation promue (SENDER_TRAVELER) n'est jamais sélectionnée.
     */
    @Query("SELECT c FROM ConversationEntity c " +
           "WHERE c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY AND c.deletedAt IS NULL " +
           "AND COALESCE(c.lastActivityAt, c.createdAt) < :cutoff")
    java.util.List<ConversationEntity> findStaleInquiries(@Param("cutoff") java.time.LocalDateTime cutoff);

    /**
     * Réserve une INQUIRY inactive en vue de sa purge : suppression logique GARDÉE, atomique (aucune
     * entité périmée réécrite). Rend 0 si, entre la sélection et maintenant, la conversation a été
     * promue (kind), supprimée ou réveillée (activité plus récente que {@code cutoff}) : à ignorer.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.deletedAt = :now " +
           "WHERE c.id = :id AND c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY " +
           "AND c.deletedAt IS NULL AND COALESCE(c.lastActivityAt, c.createdAt) < :cutoff")
    int reserveStaleInquiry(@Param("id") UUID id, @Param("now") java.time.LocalDateTime now,
                            @Param("cutoff") java.time.LocalDateTime cutoff);

    /**
     * Annule {@link #reserveStaleInquiry} quand l'effacement Firestore a échoué ou que la
     * conversation est à garder : n'annule que SA réservation ({@code deleted_at} = date posée).
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.deletedAt = NULL " +
           "WHERE c.id = :id AND c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY " +
           "AND c.deletedAt = :reservedAt")
    int releaseInquiryReservation(@Param("id") UUID id, @Param("reservedAt") java.time.LocalDateTime reservedAt);

    /**
     * Promotion gardée d'une INQUIRY ouverte en conversation de réservation : UPDATE ciblé (jamais
     * l'écriture complète d'une entité lue plus tôt, qui pourrait défaire une réservation de purge
     * posée entre-temps). 0 ligne : plus INQUIRY, fermée, supprimée, ou supprimée par l'un des deux
     * participants (un fil qu'un utilisateur a supprimé ne devient jamais la conversation de la
     * réservation : un fil neuf s'ouvrira à l'acceptation).
     *
     * <p>{@code inquiry_first_message_at} est posé s'il manque (promotion avant tout message) : sans
     * lui, un reverrouillage ultérieur ferait disparaître le fil de la liste du créateur, qui le
     * voyait depuis la promotion.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.bidId = :bidId, " +
           "c.kind = com.yadony.api.messaging.ConversationKind.SENDER_TRAVELER, " +
           "c.quotaLiftedAt = :at, c.lastActivityAt = :at, " +
           "c.inquiryFirstMessageAt = COALESCE(c.inquiryFirstMessageAt, :at) " +
           "WHERE c.id = :id AND c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY " +
           "AND c.deletedAt IS NULL AND c.closedAt IS NULL " +
           "AND c.senderDeletedAt IS NULL AND c.travelerDeletedAt IS NULL")
    int promoteInquiryGuarded(@Param("id") UUID id, @Param("bidId") UUID bidId,
                              @Param("at") java.time.LocalDateTime at);

    /**
     * Promotion gardée d'une question SANS trajet (GP Pro) : mêmes gardes et mêmes effets que
     * {@link #promoteInquiryGuarded}, et l'annonce de la demande est posée. La conversation devient
     * celle de ce trajet (elle sort de {@code conversations_inquiry_traveler_active_idx} et entre
     * dans {@code conversations_inquiry_active_idx}), ce qui permet aussi son reverrouillage.
     * 0 ligne : plus une question sans trajet ouverte, ou supprimée par l'un des deux.
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.bidId = :bidId, c.announcementId = :announcementId, " +
           "c.kind = com.yadony.api.messaging.ConversationKind.SENDER_TRAVELER, " +
           "c.quotaLiftedAt = :at, c.lastActivityAt = :at, " +
           "c.inquiryFirstMessageAt = COALESCE(c.inquiryFirstMessageAt, :at) " +
           "WHERE c.id = :id AND c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY " +
           "AND c.announcementId IS NULL " +
           "AND c.deletedAt IS NULL AND c.closedAt IS NULL " +
           "AND c.senderDeletedAt IS NULL AND c.travelerDeletedAt IS NULL")
    int promoteTravelerInquiryGuarded(@Param("id") UUID id, @Param("bidId") UUID bidId,
                                      @Param("announcementId") UUID announcementId,
                                      @Param("at") java.time.LocalDateTime at);

    /** Re-verrouillage gardé d'une conversation promue ouverte en INQUIRY (même logique que la promotion). */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ConversationEntity c SET c.bidId = NULL, " +
           "c.kind = com.yadony.api.messaging.ConversationKind.INQUIRY, " +
           "c.quotaLiftedAt = NULL, c.lastActivityAt = :at " +
           "WHERE c.id = :id AND c.kind = com.yadony.api.messaging.ConversationKind.SENDER_TRAVELER " +
           "AND c.deletedAt IS NULL AND c.closedAt IS NULL " +
           "AND c.askerId IS NOT NULL AND c.announcementId IS NOT NULL")
    int relockInquiryGuarded(@Param("id") UUID id, @Param("at") java.time.LocalDateTime at);

    /**
     * Conversations de la modération, filtrables : seulement celles qui ont un signalement ouvert sur
     * un message ({@code reports.target_id} = {@code conversations.id}), et/ou dont un participant est
     * l'un de ces comptes. Les drapeaux évitent un {@code IN ()} vide : {@code userIds} n'est lu que si
     * {@code filterUsers} est vrai (passer alors une liste non vide).
     */
    @Query("SELECT c FROM ConversationEntity c "
            + "WHERE (:onlyFlagged = false OR c.id IN (SELECT r.targetId FROM com.yadony.api.signalements.ReportEntity r "
            + "WHERE r.targetType = com.yadony.api.signalements.ReportTargetType.MESSAGE "
            + "AND r.status = com.yadony.api.signalements.ReportStatus.OPEN)) "
            + "AND (:filterUsers = false OR c.senderId IN :userIds OR c.travelerId IN :userIds)")
    Page<ConversationEntity> findForModeration(@Param("onlyFlagged") boolean onlyFlagged,
                                               @Param("filterUsers") boolean filterUsers,
                                               @Param("userIds") Collection<UUID> userIds,
                                               Pageable pageable);
}
