package com.yadony.api.company;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Lien entre une société et un membre de son équipe : voyageur (porteur de trajets) ou magasinier, rattaché à un
 * magasin de la société.
 */
@Entity
@Table(name = "company_members")
@Where(clause = "deleted_at IS NULL")
public class CompanyMemberEntity extends BaseEntity {

    @Column(name = "company_id", nullable = false)
    private UUID companyId;

    @Column(name = "member_id", nullable = false)
    private UUID memberId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private CompanyMemberStatus status = CompanyMemberStatus.INVITED;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 20)
    private CompanyMemberRole role = CompanyMemberRole.TRAVELER;

    /** Magasin du magasinier ; nul pour un voyageur. */
    @Column(name = "store_id")
    private UUID storeId;

    @Column(name = "invited_at", nullable = false)
    private OffsetDateTime invitedAt;

    @Column(name = "responded_at")
    private OffsetDateTime respondedAt;

    protected CompanyMemberEntity() {}

    /** Lien voyageur. */
    public CompanyMemberEntity(UUID companyId, UUID memberId, OffsetDateTime invitedAt) {
        this(companyId, memberId, invitedAt, CompanyMemberRole.TRAVELER, null);
    }

    public CompanyMemberEntity(UUID companyId, UUID memberId, OffsetDateTime invitedAt, CompanyMemberRole role,
                               UUID storeId) {
        this.companyId = companyId;
        this.memberId = memberId;
        this.invitedAt = invitedAt;
        this.role = role;
        this.storeId = storeId;
    }

    public UUID getCompanyId() { return companyId; }

    public UUID getMemberId() { return memberId; }

    public CompanyMemberStatus getStatus() { return status; }

    public CompanyMemberRole getRole() { return role; }

    public UUID getStoreId() { return storeId; }

    public OffsetDateTime getInvitedAt() { return invitedAt; }

    public OffsetDateTime getRespondedAt() { return respondedAt; }

    public void moveTo(CompanyMemberStatus newStatus, OffsetDateTime at) {
        this.status = newStatus;
        this.respondedAt = at;
    }

    public void changeStore(UUID newStoreId) {
        this.storeId = newStoreId;
    }
}
