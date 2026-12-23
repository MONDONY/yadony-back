package com.yadony.api.rewards.wheel;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface RewardGrantRepository extends JpaRepository<RewardGrantEntity, UUID> {
}
