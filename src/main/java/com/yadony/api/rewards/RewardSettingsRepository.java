package com.yadony.api.rewards;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RewardSettingsRepository extends JpaRepository<RewardSettingsEntity, Short> {

    /** La ligne unique, verrouillée en écriture jusqu'à la fin de la transaction : deux administrateurs s'enchaînent. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RewardSettingsEntity r where r.id = :id")
    Optional<RewardSettingsEntity> findForUpdate(@Param("id") Short id);
}
