package com.yadony.api.rewards.wheel;

import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.rewards.wheel.config.PrizeType;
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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Un gain de roue : code de réduction ({@code promoCodeId}, {@code feePercent}, {@code expiresAt}) ou solde
 * ({@code amount}, {@code currency}). Un seul par ({@code source}, {@code reference}). Écrit une fois.
 */
@Entity
@Table(name = "reward_grants",
        uniqueConstraints = @UniqueConstraint(name = "uq_reward_grants_reference",
                columnNames = {"source", "reference"}))
public class RewardGrantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    /** {@code WHEEL} ou {@code WHEEL_GOLD}. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 30)
    private PromoCodeOrigin source;

    /** Le tour qui a gagné. */
    @Column(nullable = false, updatable = false, length = 100)
    private String reference;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private PrizeType type;

    @Column(name = "fee_percent", updatable = false)
    private Integer feePercent;

    @Column(name = "promo_code_id", updatable = false, unique = true)
    private UUID promoCodeId;

    @Column(updatable = false, precision = 8, scale = 2)
    private BigDecimal amount;

    @Column(updatable = false, length = 3)
    private String currency;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false, columnDefinition = "jsonb")
    private String prize;

    @Column(name = "obtained_at", nullable = false, updatable = false)
    private LocalDateTime obtainedAt;

    @Column(name = "expires_at", updatable = false)
    private LocalDateTime expiresAt;

    protected RewardGrantEntity() {
        // Hibernate
    }

    static RewardGrantEntity code(UUID userId, PromoCodeOrigin source, String reference, int feePercent,
                                  UUID promoCodeId, String prize, LocalDateTime obtainedAt, LocalDateTime expiresAt) {
        RewardGrantEntity g = new RewardGrantEntity();
        g.userId = userId;
        g.source = source;
        g.reference = reference;
        g.type = PrizeType.FEE_CODE;
        g.feePercent = feePercent;
        g.promoCodeId = promoCodeId;
        g.prize = prize;
        g.obtainedAt = obtainedAt;
        g.expiresAt = expiresAt;
        return g;
    }

    /** Un solde offert : ni code, ni date de fin. */
    static RewardGrantEntity wallet(UUID userId, PromoCodeOrigin source, String reference, BigDecimal amount,
                                    String currency, String prize, LocalDateTime obtainedAt) {
        RewardGrantEntity g = new RewardGrantEntity();
        g.userId = userId;
        g.source = source;
        g.reference = reference;
        g.type = PrizeType.WALLET;
        g.amount = amount;
        g.currency = currency;
        g.prize = prize;
        g.obtainedAt = obtainedAt;
        return g;
    }

    public UUID getId() { return id; }
    public UUID getUserId() { return userId; }
    public PromoCodeOrigin getSource() { return source; }
    public String getReference() { return reference; }
    public PrizeType getType() { return type; }
    public Integer getFeePercent() { return feePercent; }
    public UUID getPromoCodeId() { return promoCodeId; }
    public BigDecimal getAmount() { return amount; }
    public String getCurrency() { return currency; }
    public String getPrize() { return prize; }
    public LocalDateTime getObtainedAt() { return obtainedAt; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
}
