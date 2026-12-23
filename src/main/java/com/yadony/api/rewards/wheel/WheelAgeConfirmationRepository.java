package com.yadony.api.rewards.wheel;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface WheelAgeConfirmationRepository extends JpaRepository<WheelAgeConfirmationEntity, UUID> {
}
