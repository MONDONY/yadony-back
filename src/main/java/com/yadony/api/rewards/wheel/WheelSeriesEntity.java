package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelKind;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Une série de chances d'une roue, avec ses règles figées à la création (nombre de chances, ouverture,
 * expiration). Finit au premier gain ou à zéro chance. Dates en UTC. Jamais supprimée.
 */
@Entity
@Table(name = "reward_wheel_series",
        uniqueConstraints = @UniqueConstraint(name = "uq_reward_wheel_series_origin",
                columnNames = {"user_id", "wheel", "source", "reference"}))
public class WheelSeriesEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 10)
    private WheelKind wheel;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 30)
    private WheelSeriesSource source;

    @Column(nullable = false, updatable = false, length = 100)
    private String reference;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 10)
    private WheelAudience audience;

    @Column(name = "chances_total", nullable = false, updatable = false)
    private int chancesTotal;

    @Column(name = "chances_left", nullable = false)
    private int chancesLeft;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private WheelSeriesStatus status = WheelSeriesStatus.ACTIVE;

    @Column(name = "available_at", nullable = false, updatable = false)
    private LocalDateTime availableAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "suspended_at")
    private LocalDateTime suspendedAt;

    @Column(name = "ended_at")
    private LocalDateTime endedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    protected WheelSeriesEntity() {
        // Hibernate
    }

    static WheelSeriesEntity open(UUID userId, WheelKind wheel, WheelSeriesSource source, String reference,
                                  WheelAudience audience, int chances, LocalDateTime availableAt,
                                  LocalDateTime expiresAt, LocalDateTime now) {
        WheelSeriesEntity s = new WheelSeriesEntity();
        s.userId = userId;
        s.wheel = wheel;
        s.source = source;
        s.reference = reference;
        s.audience = audience;
        s.chancesTotal = chances;
        s.chancesLeft = chances;
        s.availableAt = availableAt;
        s.expiresAt = expiresAt;
        s.createdAt = now;
        return s;
    }

    boolean isCooldown() {
        return source == WheelSeriesSource.COOLDOWN;
    }

    boolean isExpiredAt(LocalDateTime now) {
        return status == WheelSeriesStatus.ACTIVE && !expiresAt.isAfter(now);
    }

    boolean isPlayableAt(LocalDateTime now) {
        return status == WheelSeriesStatus.ACTIVE && chancesLeft > 0
                && !availableAt.isAfter(now) && expiresAt.isAfter(now);
    }

    /** Une chance jouée ; la série finit au premier gain ou à la dernière chance. */
    void play(boolean won, LocalDateTime now) {
        if (!isPlayableAt(now)) {
            throw new IllegalStateException("Série non jouable : " + id);
        }
        chancesLeft--;
        if (won) {
            end(WheelSeriesStatus.WON, now);
        } else if (chancesLeft == 0) {
            end(WheelSeriesStatus.LOST, now);
        }
    }

    void end(WheelSeriesStatus finalStatus, LocalDateTime at) {
        status = finalStatus;
        endedAt = at;
        suspendedAt = null;
    }

    void suspend(LocalDateTime now) {
        status = WheelSeriesStatus.SUSPENDED;
        suspendedAt = now;
    }

    /** Le temps passé en litige ne compte pas dans l'expiration. */
    void resume(LocalDateTime now) {
        expiresAt = expiresAt.plus(Duration.between(suspendedAt, now));
        status = WheelSeriesStatus.ACTIVE;
        suspendedAt = null;
    }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public WheelKind getWheel() { return wheel; }
    public WheelSeriesSource getSource() { return source; }
    public String getReference() { return reference; }
    public WheelAudience getAudience() { return audience; }
    public int getChancesTotal() { return chancesTotal; }
    public int getChancesLeft() { return chancesLeft; }
    public WheelSeriesStatus getStatus() { return status; }
    public LocalDateTime getAvailableAt() { return availableAt; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public LocalDateTime getSuspendedAt() { return suspendedAt; }
    public LocalDateTime getEndedAt() { return endedAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
