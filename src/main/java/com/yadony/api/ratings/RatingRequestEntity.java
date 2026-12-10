package com.yadony.api.ratings;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Demande d'avis après livraison : une par (noteur, noté, annonce). Elle regroupe tous les colis de la
 * même paire sur le même trajet ({@link #getBidIds()}) et porte l'échéance et le suivi des rappels.
 * Dates en UTC.
 */
@Entity
@Table(name = "rating_requests")
@Where(clause = "deleted_at IS NULL")
public class RatingRequestEntity extends BaseEntity {

    @Column(name = "rater_id", nullable = false)
    private UUID raterId;

    @Column(name = "rated_user_id", nullable = false)
    private UUID ratedUserId;

    @Column(name = "announcement_id", nullable = false)
    private UUID announcementId;

    @Enumerated(EnumType.STRING)
    @Column(name = "rater_role", nullable = false, length = 20)
    private RatingRaterRole raterRole;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private RatingRequestStatus status = RatingRequestStatus.PENDING;

    @Column(name = "first_delivered_at", nullable = false)
    private LocalDateTime firstDeliveredAt;

    @Column(name = "last_delivered_at", nullable = false)
    private LocalDateTime lastDeliveredAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "reminder_count", nullable = false)
    private short reminderCount = 0;

    @Column(name = "last_reminder_at")
    private LocalDateTime lastReminderAt;

    @Column(name = "on_hold", nullable = false)
    private boolean onHold = false;

    @Column(name = "rating_id")
    private UUID ratingId;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "rating_request_bids", joinColumns = @JoinColumn(name = "request_id"))
    @Column(name = "bid_id", nullable = false)
    private Set<UUID> bidIds = new HashSet<>();

    public UUID getRaterId() { return raterId; }
    public void setRaterId(UUID raterId) { this.raterId = raterId; }

    public UUID getRatedUserId() { return ratedUserId; }
    public void setRatedUserId(UUID ratedUserId) { this.ratedUserId = ratedUserId; }

    public UUID getAnnouncementId() { return announcementId; }
    public void setAnnouncementId(UUID announcementId) { this.announcementId = announcementId; }

    public RatingRaterRole getRaterRole() { return raterRole; }
    public void setRaterRole(RatingRaterRole raterRole) { this.raterRole = raterRole; }

    public RatingRequestStatus getStatus() { return status; }
    public void setStatus(RatingRequestStatus status) { this.status = status; }

    public LocalDateTime getFirstDeliveredAt() { return firstDeliveredAt; }
    public void setFirstDeliveredAt(LocalDateTime firstDeliveredAt) { this.firstDeliveredAt = firstDeliveredAt; }

    public LocalDateTime getLastDeliveredAt() { return lastDeliveredAt; }
    public void setLastDeliveredAt(LocalDateTime lastDeliveredAt) { this.lastDeliveredAt = lastDeliveredAt; }

    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }

    public short getReminderCount() { return reminderCount; }
    public void setReminderCount(short reminderCount) { this.reminderCount = reminderCount; }

    public LocalDateTime getLastReminderAt() { return lastReminderAt; }
    public void setLastReminderAt(LocalDateTime lastReminderAt) { this.lastReminderAt = lastReminderAt; }

    public boolean isOnHold() { return onHold; }
    public void setOnHold(boolean onHold) { this.onHold = onHold; }

    public UUID getRatingId() { return ratingId; }
    public void setRatingId(UUID ratingId) { this.ratingId = ratingId; }

    public Set<UUID> getBidIds() { return bidIds; }
    public void setBidIds(Set<UUID> bidIds) { this.bidIds = bidIds; }
}
