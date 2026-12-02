package com.yadony.api.tracking.declaration;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Déclaration qu'une étape du colis (remise ou livraison) a eu lieu, en attente de la réponse de
 * l'autre partie. Toutes les dates sont en UTC.
 */
@Entity
@Table(name = "handover_declarations")
@Where(clause = "deleted_at IS NULL")
public class HandoverDeclarationEntity extends BaseEntity {

    @Column(name = "bid_id", nullable = false)
    private UUID bidId;

    @Column(name = "announcement_id", nullable = false)
    private UUID announcementId;

    @Enumerated(EnumType.STRING)
    @Column(name = "stage", nullable = false, length = 20)
    private DeclarationStage stage;

    @Enumerated(EnumType.STRING)
    @Column(name = "declared_by", nullable = false, length = 20)
    private DeclarationParty declaredBy;

    /** Vide tant que la déclaration n'a pas été faite (statut ASKED). */
    @Column(name = "declarer_id")
    private UUID declarerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private DeclarationStatus status;

    @Column(name = "declared_at")
    private LocalDateTime declaredAt;

    /**
     * Réponse de la partie interrogée. Déclaration close : heure de la confirmation, du démenti, du retrait. Question
     * {@code ASKED} : heure du dernier « Pas encore », effacée par la relance suivante et par la déclaration elle-même ;
     * renseignée, elle signale que la question est reportée jusqu'à {@code nextReminderAt} (champ {@code snoozedUntil}
     * de la liste « à confirmer »).
     */
    @Column(name = "responded_at")
    private LocalDateTime respondedAt;

    @Column(name = "response_photo_key", length = 512)
    private String responsePhotoKey;

    @Column(name = "declaration_photo_key", length = 512)
    private String declarationPhotoKey;

    @Column(name = "auto_confirm_at")
    private LocalDateTime autoConfirmAt;

    @Column(name = "reminder_count", nullable = false)
    private int reminderCount;

    @Column(name = "next_reminder_at")
    private LocalDateTime nextReminderAt;

    @Column(name = "dispute_id")
    private UUID disputeId;

    /** Type du litige ouvert par cette déclaration ({@code DisputeTypes}), vide sans litige. */
    @Column(name = "dispute_type", length = 50)
    private String disputeType;

    @Column(name = "notice_acknowledged_at")
    private LocalDateTime noticeAcknowledgedAt;

    public UUID getBidId() { return bidId; }
    public void setBidId(UUID bidId) { this.bidId = bidId; }
    public UUID getAnnouncementId() { return announcementId; }
    public void setAnnouncementId(UUID announcementId) { this.announcementId = announcementId; }
    public DeclarationStage getStage() { return stage; }
    public void setStage(DeclarationStage stage) { this.stage = stage; }
    public DeclarationParty getDeclaredBy() { return declaredBy; }
    public void setDeclaredBy(DeclarationParty declaredBy) { this.declaredBy = declaredBy; }
    public UUID getDeclarerId() { return declarerId; }
    public void setDeclarerId(UUID declarerId) { this.declarerId = declarerId; }
    public DeclarationStatus getStatus() { return status; }
    public void setStatus(DeclarationStatus status) { this.status = status; }
    public LocalDateTime getDeclaredAt() { return declaredAt; }
    public void setDeclaredAt(LocalDateTime declaredAt) { this.declaredAt = declaredAt; }
    public LocalDateTime getRespondedAt() { return respondedAt; }
    public void setRespondedAt(LocalDateTime respondedAt) { this.respondedAt = respondedAt; }
    public String getResponsePhotoKey() { return responsePhotoKey; }
    public void setResponsePhotoKey(String responsePhotoKey) { this.responsePhotoKey = responsePhotoKey; }
    public String getDeclarationPhotoKey() { return declarationPhotoKey; }
    public void setDeclarationPhotoKey(String declarationPhotoKey) { this.declarationPhotoKey = declarationPhotoKey; }
    public LocalDateTime getAutoConfirmAt() { return autoConfirmAt; }
    public void setAutoConfirmAt(LocalDateTime autoConfirmAt) { this.autoConfirmAt = autoConfirmAt; }
    public int getReminderCount() { return reminderCount; }
    public void setReminderCount(int reminderCount) { this.reminderCount = reminderCount; }
    public LocalDateTime getNextReminderAt() { return nextReminderAt; }
    public void setNextReminderAt(LocalDateTime nextReminderAt) { this.nextReminderAt = nextReminderAt; }
    public UUID getDisputeId() { return disputeId; }
    public void setDisputeId(UUID disputeId) { this.disputeId = disputeId; }
    public String getDisputeType() { return disputeType; }
    public void setDisputeType(String disputeType) { this.disputeType = disputeType; }
    public LocalDateTime getNoticeAcknowledgedAt() { return noticeAcknowledgedAt; }
    public void setNoticeAcknowledgedAt(LocalDateTime noticeAcknowledgedAt) { this.noticeAcknowledgedAt = noticeAcknowledgedAt; }

    /**
     * Aucune partie n'a fait cette déclaration ({@code declarerId} vide) : la tâche planifiée l'a créée, question posée
     * ({@code ASKED}) ou escalade sans réponse ({@code HANDOVER_UNCONFIRMED}). {@code declaredBy} ne dit alors que la
     * partie à qui la question est posée, pas un auteur (recette du 01/12, D-6).
     */
    public boolean noPartyDeclared() {
        return declarerId == null;
    }
}
