package com.yadony.api.company;

import com.yadony.api.matching.TransportMode;
import com.yadony.api.tracking.TrackingEventType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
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

    /**
     * Étapes du suivi faites par ce membre ({@code tracking_events.actor_id}, index {@code idx_tracking_events_actor})
     * sur les trajets créés par cette société, les plus récentes d'abord (écran 11). Aucun nom de client, aucun
     * téléphone, aucun montant : numéro de suivi, étape, heure et magasin seulement.
     */
    @Query(value = "SELECT t.bidId AS bidId, b.trackingNumber AS trackingNumber, t.eventType AS step, "
            + "t.scannedAt AS scannedAt, t.storeId AS storeId, s.name AS storeName, "
            + "a.transportMode AS transportMode, a.departureStoreId AS departureStoreId "
            + "FROM TrackingEventEntity t JOIN BidEntity b ON b.id = t.bidId "
            + "JOIN AnnouncementEntity a ON a.id = b.announcementId LEFT JOIN StoreEntity s ON s.id = t.storeId "
            + "WHERE t.actorId = :memberId AND a.travelerId = :companyId ORDER BY t.scannedAt DESC, t.id DESC",
            countQuery = "SELECT COUNT(t) FROM TrackingEventEntity t JOIN BidEntity b ON b.id = t.bidId "
                    + "JOIN AnnouncementEntity a ON a.id = b.announcementId "
                    + "WHERE t.actorId = :memberId AND a.travelerId = :companyId")
    Page<MemberActivityRow> findMemberActivity(@Param("companyId") UUID companyId, @Param("memberId") UUID memberId,
                                               Pageable pageable);

    /** Une étape d'un membre, telle que la lit sa société. */
    interface MemberActivityRow {
        UUID getBidId();
        String getTrackingNumber();
        TrackingEventType getStep();
        LocalDateTime getScannedAt();
        UUID getStoreId();
        String getStoreName();
        TransportMode getTransportMode();
        UUID getDepartureStoreId();
    }
}
