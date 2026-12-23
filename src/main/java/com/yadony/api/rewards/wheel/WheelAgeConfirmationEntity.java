package com.yadony.api.rewards.wheel;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** Le compte a déclaré avoir 18 ans ou plus. Une ligne par compte, écrite une fois. */
@Entity
@Table(name = "reward_wheel_age_confirmations")
public class WheelAgeConfirmationEntity {

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "confirmed_at", nullable = false, updatable = false)
    private LocalDateTime confirmedAt;

    protected WheelAgeConfirmationEntity() {
        // Hibernate
    }

    WheelAgeConfirmationEntity(UUID userId, LocalDateTime confirmedAt) {
        this.userId = userId;
        this.confirmedAt = confirmedAt;
    }

    public UUID getUserId() { return userId; }
    public LocalDateTime getConfirmedAt() { return confirmedAt; }
}
