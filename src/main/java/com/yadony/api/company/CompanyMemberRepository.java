package com.yadony.api.company;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CompanyMemberRepository extends JpaRepository<CompanyMemberEntity, UUID> {

    List<CompanyMemberEntity> findByCompanyIdAndStatusInOrderByInvitedAtDesc(
            UUID companyId, Collection<CompanyMemberStatus> statuses);

    List<CompanyMemberEntity> findByMemberIdAndStatusOrderByInvitedAtDesc(UUID memberId, CompanyMemberStatus status);

    boolean existsByCompanyIdAndMemberIdAndStatus(UUID companyId, UUID memberId, CompanyMemberStatus status);

    boolean existsByCompanyIdAndMemberIdAndStatusIn(UUID companyId, UUID memberId,
                                                    Collection<CompanyMemberStatus> statuses);

    boolean existsByCompanyIdAndStatus(UUID companyId, CompanyMemberStatus status);

    long countByCompanyIdAndStatus(UUID companyId, CompanyMemberStatus status);

    Optional<CompanyMemberEntity> findFirstByCompanyIdAndMemberIdAndStatusInOrderByRespondedAtDesc(
            UUID companyId, UUID memberId, Collection<CompanyMemberStatus> statuses);
}
