package com.yadony.api.rewards.wheel;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface RewardGrantRepository extends JpaRepository<RewardGrantEntity, UUID> {

    /** {@code reference} : l'id du tour gagnant. */
    Optional<RewardGrantEntity> findByReference(String reference);
}
