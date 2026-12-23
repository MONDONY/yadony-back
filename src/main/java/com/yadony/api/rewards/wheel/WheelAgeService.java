package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/** Déclaration de majorité, pour les comptes sans date de naissance ({@link WheelEligibility#gate}). */
@Service
public class WheelAgeService {

    private final WheelAgeConfirmationRepository repository;
    private final WheelEligibility eligibility;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final WheelClock clock;

    public WheelAgeService(WheelAgeConfirmationRepository repository, WheelEligibility eligibility,
                           UserRepository userRepository, AuditService auditService, WheelClock clock) {
        this.repository = repository;
        this.eligibility = eligibility;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.clock = clock;
    }

    /** Garde la première confirmation ; sous le verrou du compte, deux envois simultanés n'en écrivent qu'une. */
    @Transactional
    public void confirm(String firebaseUid, boolean adult) {
        if (!adult) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "wheel-age-required",
                    "problem.wheel-age-required");
        }
        UUID userId = eligibility.user(firebaseUid).getId();
        userRepository.lockForUpdate(userId);
        if (repository.existsById(userId)) {
            return;
        }
        LocalDateTime now = clock.now();
        repository.save(new WheelAgeConfirmationEntity(userId, now));
        auditService.log("USER", userId, "WHEEL_AGE_CONFIRMED", userId,
                Map.of("confirmedAt", WheelClock.instant(now).toString()));
    }
}
