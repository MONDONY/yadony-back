package com.yadony.api.company;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.Where;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Lien d'invitation d'une société (envoyé par WhatsApp). Ne porte que l'empreinte SHA-256 du jeton, jamais le jeton.
 * Actif tant qu'il n'est ni utilisé, ni révoqué, ni expiré.
 */
@Entity
@Table(name = "company_invite_links")
@Where(clause = "deleted_at IS NULL")
public class InviteLinkEntity extends BaseEntity {

    @Column(name = "company_id", nullable = false, updatable = false)
    private UUID companyId;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 20, updatable = false)
    private CompanyMemberRole role;

    /** Magasin du futur magasinier ; nul pour un voyageur. */
    @Column(name = "store_id", updatable = false)
    private UUID storeId;

    /** SHA-256 du jeton en hexadécimal minuscule. {@code CHAR(64)} en base (validé par le schéma Postgres). */
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "token_hash", nullable = false, length = 64, unique = true, updatable = false)
    private String tokenHash;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private OffsetDateTime expiresAt;

    @Column(name = "used_at")
    private OffsetDateTime usedAt;

    @Column(name = "used_by")
    private UUID usedBy;

    @Column(name = "revoked_at")
    private OffsetDateTime revokedAt;

    protected InviteLinkEntity() {
        // Hibernate
    }

    public InviteLinkEntity(UUID companyId, CompanyMemberRole role, UUID storeId, String tokenHash,
                            OffsetDateTime expiresAt) {
        this.companyId = companyId;
        this.role = role;
        this.storeId = storeId;
        this.tokenHash = tokenHash;
        this.expiresAt = expiresAt;
    }

    public UUID getCompanyId() { return companyId; }

    public CompanyMemberRole getRole() { return role; }

    public UUID getStoreId() { return storeId; }

    public String getTokenHash() { return tokenHash; }

    public OffsetDateTime getExpiresAt() { return expiresAt; }

    public OffsetDateTime getUsedAt() { return usedAt; }

    public UUID getUsedBy() { return usedBy; }

    public OffsetDateTime getRevokedAt() { return revokedAt; }

    /** Ni utilisé, ni révoqué, ni expiré à {@code now}. */
    public boolean isActive(OffsetDateTime now) {
        return usedAt == null && revokedAt == null && expiresAt.isAfter(now);
    }

    public void markUsed(UUID userId, OffsetDateTime at) {
        this.usedBy = userId;
        this.usedAt = at;
    }

    public void revoke(OffsetDateTime at) {
        this.revokedAt = at;
    }
}
