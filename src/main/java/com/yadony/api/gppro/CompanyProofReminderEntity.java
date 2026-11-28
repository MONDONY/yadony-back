package com.yadony.api.gppro;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Marqueur des rappels de justificatif d'une société (V407), une ligne par société. À part de
 * {@link CompanyProofEntity} : une société qui n'a jamais rien déposé n'y a aucune ligne.
 */
@Entity
@Table(name = "company_proof_reminders")
@Where(clause = "deleted_at IS NULL")
public class CompanyProofReminderEntity extends BaseEntity {

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    /** Dernier rappel envoyé, quelle qu'en soit la source : borne la relance hebdomadaire. */
    @Column(name = "last_reminder_at")
    private LocalDateTime lastReminderAt;

    /** Rappel unique après une livraison payée en espèces. */
    @Column(name = "cash_reminder_sent_at")
    private LocalDateTime cashReminderSentAt;

    protected CompanyProofReminderEntity() {
    }

    public CompanyProofReminderEntity(UUID userId) {
        this.userId = userId;
    }

    public UUID getUserId() { return userId; }

    public LocalDateTime getLastReminderAt() { return lastReminderAt; }
    public void setLastReminderAt(LocalDateTime lastReminderAt) { this.lastReminderAt = lastReminderAt; }

    public LocalDateTime getCashReminderSentAt() { return cashReminderSentAt; }
    public void setCashReminderSentAt(LocalDateTime cashReminderSentAt) { this.cashReminderSentAt = cashReminderSentAt; }
}
