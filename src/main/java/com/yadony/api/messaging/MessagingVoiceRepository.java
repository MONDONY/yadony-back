package com.yadony.api.messaging;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MessagingVoiceRepository extends JpaRepository<MessagingVoiceEntity, UUID> {

    Optional<MessagingVoiceEntity> findByConversationIdAndFirestoreMessageId(UUID conversationId,
                                                                             String firestoreMessageId);

    /** Vocaux d'une conversation, purgés compris (lecture admin, purge de la conversation). */
    List<MessagingVoiceEntity> findByConversationId(UUID conversationId);

    /** Vocaux encore présents d'un bid, toutes conversations confondues (expéditeur et destinataire). */
    @Query("SELECT v FROM MessagingVoiceEntity v WHERE v.bidId = :bidId AND v.purgedAt IS NULL")
    List<MessagingVoiceEntity> findLiveByBidId(@Param("bidId") UUID bidId);

    /** Bids ayant au moins un vocal encore présent : point d'entrée de la purge planifiée. */
    @Query("SELECT DISTINCT v.bidId FROM MessagingVoiceEntity v WHERE v.purgedAt IS NULL")
    List<UUID> findBidIdsWithLiveVoices();
}
