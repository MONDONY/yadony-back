package com.yadony.api.vitrine;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/** Affiche de couverture d'un GP Pro (V427). L'image est gardée entière, {@code focalY} dit quelle bande montrer. */
@Entity
@Table(name = "traveler_posters")
@Where(clause = "deleted_at IS NULL")
public class VitrinePosterEntity extends BaseEntity {

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "storage_key", nullable = false, length = 500)
    private String storageKey;

    @Column(name = "focal_y", nullable = false, precision = 4, scale = 3)
    private BigDecimal focalY;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private VitrinePosterStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "reject_reason", length = 24)
    private VitrinePosterRejectReason rejectReason;

    @Column(name = "reviewed_by")
    private UUID reviewedBy;

    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;

    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }

    public String getStorageKey() { return storageKey; }
    public void setStorageKey(String storageKey) { this.storageKey = storageKey; }

    public BigDecimal getFocalY() { return focalY; }
    public void setFocalY(BigDecimal focalY) { this.focalY = focalY; }

    public VitrinePosterStatus getStatus() { return status; }
    public void setStatus(VitrinePosterStatus status) { this.status = status; }

    public VitrinePosterRejectReason getRejectReason() { return rejectReason; }
    public void setRejectReason(VitrinePosterRejectReason rejectReason) { this.rejectReason = rejectReason; }

    public UUID getReviewedBy() { return reviewedBy; }
    public void setReviewedBy(UUID reviewedBy) { this.reviewedBy = reviewedBy; }

    public LocalDateTime getReviewedAt() { return reviewedAt; }
    public void setReviewedAt(LocalDateTime reviewedAt) { this.reviewedAt = reviewedAt; }
}
