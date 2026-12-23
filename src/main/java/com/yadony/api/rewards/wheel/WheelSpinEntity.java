package com.yadony.api.rewards.wheel;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Un tour joué. {@code prize} est le lot tel que réglé au tirage (JSON, nul si perdu) : aucun changement de
 * réglage ne modifie un gain. {@code response} est la réponse rendue, resservie si la clé revient.
 */
@Entity
@Table(name = "reward_wheel_spins",
        uniqueConstraints = @UniqueConstraint(name = "uq_reward_wheel_spins_key",
                columnNames = {"user_id", "idempotency_key"}))
public class WheelSpinEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "series_id", nullable = false, updatable = false)
    private UUID seriesId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 10)
    private WheelKind wheel;

    @Column(name = "idempotency_key", nullable = false, updatable = false)
    private UUID idempotencyKey;

    @Column(name = "config_version", updatable = false)
    private UUID configVersion;

    @Column(nullable = false, updatable = false)
    private boolean won;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(updatable = false, columnDefinition = "jsonb")
    private String prize;

    @Column(name = "segment_index", nullable = false, updatable = false)
    private int segmentIndex;

    @Column(columnDefinition = "text")
    private String response;

    @Column(name = "played_at", nullable = false, updatable = false)
    private LocalDateTime playedAt;

    protected WheelSpinEntity() {
        // Hibernate
    }

    static WheelSpinEntity of(WheelSeriesEntity series, UUID idempotencyKey, UUID configVersion, String prize,
                              int segmentIndex, LocalDateTime now) {
        WheelSpinEntity s = new WheelSpinEntity();
        s.userId = series.getUserId();
        s.seriesId = series.getId();
        s.wheel = series.getWheel();
        s.idempotencyKey = idempotencyKey;
        s.configVersion = configVersion;
        s.won = prize != null;
        s.prize = prize;
        s.segmentIndex = segmentIndex;
        s.playedAt = now;
        return s;
    }

    void setResponse(String response) { this.response = response; }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public UUID getSeriesId() { return seriesId; }
    public WheelKind getWheel() { return wheel; }
    public UUID getIdempotencyKey() { return idempotencyKey; }
    public UUID getConfigVersion() { return configVersion; }
    public boolean isWon() { return won; }
    public String getPrize() { return prize; }
    public int getSegmentIndex() { return segmentIndex; }
    public String getResponse() { return response; }
    public LocalDateTime getPlayedAt() { return playedAt; }
}
