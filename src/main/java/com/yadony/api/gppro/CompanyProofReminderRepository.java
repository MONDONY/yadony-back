package com.yadony.api.gppro;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CompanyProofReminderRepository extends JpaRepository<CompanyProofReminderEntity, UUID> {

    Optional<CompanyProofReminderEntity> findByUserId(UUID userId);

    /**
     * GP Pro actifs avec raison sociale et pays, sans justificatif en attente ni accepté, pas relancés depuis
     * {@code cutoff}. Première passe en base : le numéro d'entreprise (chiffré, jamais dans un WHERE) et la règle
     * exacte de société se tranchent ensuite par {@code CompanyPolicy}.
     */
    @Query("""
        SELECT u.id FROM UserEntity u
        WHERE u.gpPro = true
          AND u.businessName IS NOT NULL AND u.businessCountry IS NOT NULL
          AND u.status = com.yadony.api.auth.UserStatus.ACTIVE AND u.deletionRequestedAt IS NULL
          AND NOT EXISTS (SELECT p.id FROM CompanyProofEntity p WHERE p.userId = u.id
                          AND p.status IN (com.yadony.api.gppro.CompanyProofStatus.PENDING,
                                           com.yadony.api.gppro.CompanyProofStatus.ACCEPTED))
          AND NOT EXISTS (SELECT r.id FROM CompanyProofReminderEntity r WHERE r.userId = u.id
                          AND r.lastReminderAt >= :cutoff)
        ORDER BY u.id
    """)
    List<UUID> findCompanyIdsDueForReminder(@Param("cutoff") LocalDateTime cutoff);
}
