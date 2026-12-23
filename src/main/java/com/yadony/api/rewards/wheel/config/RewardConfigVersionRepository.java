package com.yadony.api.rewards.wheel.config;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface RewardConfigVersionRepository extends JpaRepository<RewardConfigVersionEntity, UUID> {

    /** La version en vigueur d'une section. */
    Optional<RewardConfigVersionEntity> findFirstBySectionOrderByVersionDesc(String section);

    /**
     * Verrou consultatif de transaction, propre à la section : deux administrateurs qui enregistrent la même
     * section s'enchaînent, même quand aucune ligne n'existe encore à verrouiller. PostgreSQL seulement (le type {@code void} du verrou est converti en texte : Hibernate ne sait pas le lire).
     */
    @Query(value = "select cast(pg_advisory_xact_lock(hashtext(:section)) as text)", nativeQuery = true)
    String lockSection(@Param("section") String section);
}
