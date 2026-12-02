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

/** Lien entre une société et un voyageur de son équipe « Mes voyageurs ». */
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

    @Column(name = "invited_at", nullable = false)
    private OffsetDateTime invitedAt;

    @Column(name = "responded_at")
    private OffsetDateTime respondedAt;

    protected CompanyMemberEntity() {}

    public CompanyMemberEntity(UUID companyId, UUID memberId, OffsetDateTime invitedAt) {
        this.companyId = companyId;
        this.memberId = memberId;
        this.invitedAt = invitedAt;
    }

    public UUID getCompanyId() { return companyId; }

    public UUID getMemberId() { return memberId; }

    public CompanyMemberStatus getStatus() { return status; }

    public OffsetDateTime getInvitedAt() { return invitedAt; }

    public OffsetDateTime getRespondedAt() { return respondedAt; }

    public void moveTo(CompanyMemberStatus newStatus, OffsetDateTime at) {
        this.status = newStatus;
        this.respondedAt = at;
    }
}
