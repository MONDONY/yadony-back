package com.yadony.api.rewards.wheel;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** Un rappel réservé : une ligne par attente, écrite par {@link WheelReminderRepository#claim}, jamais modifiée. */
@Entity
@Table(name = "reward_wheel_reminders")
public class WheelReminderEntity {

    @Id
    @Column(name = "series_id")
    private UUID seriesId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "claimed_at", nullable = false, updatable = false)
    private LocalDateTime claimedAt;

    protected WheelReminderEntity() {
        // Hibernate
    }

    public UUID getSeriesId() { return seriesId; }
    public LocalDateTime getClaimedAt() { return claimedAt; }
}
