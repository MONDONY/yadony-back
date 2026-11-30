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

    List<CompanyMemberEntity> findByMemberIdAndRoleAndStatus(UUID memberId, CompanyMemberRole role,
                                                             CompanyMemberStatus status);

    List<CompanyMemberEntity> findByStoreIdAndRoleAndStatusIn(UUID storeId, CompanyMemberRole role,
                                                              Collection<CompanyMemberStatus> statuses);

    boolean existsByCompanyIdAndMemberIdAndRoleAndStatus(UUID companyId, UUID memberId, CompanyMemberRole role,
                                                         CompanyMemberStatus status);

    boolean existsByCompanyIdAndMemberIdAndRoleAndStatusIn(UUID companyId, UUID memberId, CompanyMemberRole role,
                                                           Collection<CompanyMemberStatus> statuses);

    boolean existsByCompanyIdAndRoleAndStatus(UUID companyId, CompanyMemberRole role, CompanyMemberStatus status);

    long countByCompanyIdAndStatus(UUID companyId, CompanyMemberStatus status);

    Optional<CompanyMemberEntity> findFirstByCompanyIdAndMemberIdAndRoleAndStatusInOrderByRespondedAtDesc(
            UUID companyId, UUID memberId, CompanyMemberRole role, Collection<CompanyMemberStatus> statuses);
}
