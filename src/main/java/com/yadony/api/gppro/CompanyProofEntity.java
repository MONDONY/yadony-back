package com.yadony.api.gppro;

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
 * Dépôt d'un justificatif de société (V407) : un numéro d'entreprise, des documents
 * ({@code gp_pro_documents.company_proof_id}), ou les deux. La décision et le numéro restent après la décision ;
 * seuls les fichiers sont purgés.
 */
@Entity
@Table(name = "company_proofs")
@Where(clause = "deleted_at IS NULL")
public class CompanyProofEntity extends BaseEntity {

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    // Chiffré au repos comme users.business_registration_number. Jamais dans un WHERE, un journal, un audit,
    // un message d'erreur ni une notification.
    @Column(name = "business_registration_number", length = 255)
    @jakarta.persistence.Convert(converter = com.yadony.api.common.EncryptedStringConverter.class)
    private String businessRegistrationNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private CompanyProofStatus status = CompanyProofStatus.PENDING;

    @Column(name = "decided_by")
    private UUID decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    @Column(name = "decision_reason", length = 1000)
    private String decisionReason;

    protected CompanyProofEntity() {
    }

    /** Nouveau dépôt en attente ; {@code businessRegistrationNumber} est nul quand seuls des documents sont joints. */
    public CompanyProofEntity(UUID userId, String businessRegistrationNumber) {
        this.userId = userId;
        this.businessRegistrationNumber = businessRegistrationNumber;
    }

    public UUID getUserId() { return userId; }
    public String getBusinessRegistrationNumber() { return businessRegistrationNumber; }
    public CompanyProofStatus getStatus() { return status; }
    public UUID getDecidedBy() { return decidedBy; }
    public LocalDateTime getDecidedAt() { return decidedAt; }
    public String getDecisionReason() { return decisionReason; }

    /** Jamais le numéro : un {@code toString} peut finir dans un journal. */
    @Override
    public String toString() {
        return "CompanyProofEntity{id=" + getId() + ", status=" + status + "}";
    }
}
