package com.yadony.api.messaging;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Message vocal envoyé dans une conversation (V434).
 *
 * <p>Le message est dans Firestore (écrit par le back, jamais par le client). Cette ligne porte la
 * clé R2 du fichier audio : elle est la seule source de cette clé pour l'endpoint de lecture et la
 * purge, le document Firestore restant modifiable par un client, la base non.
 *
 * <p>{@code purgedAt} non nul : l'objet R2 a été effacé (fin de conservation ou suppression de la
 * conversation par les deux parties). Le message Firestore reste, l'app affiche « Message vocal
 * expiré ».
 */
@Entity
@Table(name = "messaging_voices")
@Where(clause = "deleted_at IS NULL")
public class MessagingVoiceEntity extends BaseEntity {

    @Column(name = "conversation_id", nullable = false)
    private UUID conversationId;

    @Column(name = "bid_id", nullable = false)
    private UUID bidId;

    @Column(name = "firestore_message_id", nullable = false, length = 40)
    private String firestoreMessageId;

    @Column(name = "sender_id", nullable = false)
    private UUID senderId;

    @Column(name = "voice_key", nullable = false)
    private String voiceKey;

    @Column(name = "duration_ms", nullable = false)
    private int durationMs;

    @Column(name = "size_bytes", nullable = false)
    private int sizeBytes;

    @Column(name = "purged_at")
    private LocalDateTime purgedAt;

    protected MessagingVoiceEntity() {}

    public MessagingVoiceEntity(UUID conversationId, UUID bidId, String firestoreMessageId, UUID senderId,
                                String voiceKey, int durationMs, int sizeBytes) {
        this.conversationId = conversationId;
        this.bidId = bidId;
        this.firestoreMessageId = firestoreMessageId;
        this.senderId = senderId;
        this.voiceKey = voiceKey;
        this.durationMs = durationMs;
        this.sizeBytes = sizeBytes;
    }

    public boolean isPurged() {
        return purgedAt != null;
    }

    /** Idempotent : garde la date de la première purge. */
    public void markPurged(LocalDateTime at) {
        if (purgedAt == null) {
            purgedAt = at;
        }
    }

    public UUID getConversationId() { return conversationId; }
    public UUID getBidId() { return bidId; }
    public String getFirestoreMessageId() { return firestoreMessageId; }
    public UUID getSenderId() { return senderId; }
    public String getVoiceKey() { return voiceKey; }
    public int getDurationMs() { return durationMs; }
    public int getSizeBytes() { return sizeBytes; }
    public LocalDateTime getPurgedAt() { return purgedAt; }
}
