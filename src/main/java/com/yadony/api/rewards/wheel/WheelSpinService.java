package com.yadony.api.rewards.wheel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSettings;
import com.yadony.api.rewards.wheel.dto.WheelSpinResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Un tour de roue. Tout se passe dans une transaction, sous le verrou de la ligne du compte puis de ses
 * séries : la clé, les chances et le plafond du mois sont relus sous ce verrou, donc deux tours simultanés
 * passent l'un après l'autre. Le tirage est fait ici, jamais par l'app.
 */
@Service
public class WheelSpinService {

    private final WheelEligibility eligibility;
    private final WheelStateService stateService;
    private final WheelSeriesService seriesService;
    private final WheelSpinRepository spinRepository;
    private final RewardGrantService grantService;
    private final UserRepository userRepository;
    private final WheelConfigService config;
    private final AuditService auditService;
    private final ObjectMapper mapper;
    private final WheelClock clock;
    private final TransactionTemplate transaction;
    private final RandomGenerator random;

    @Autowired
    public WheelSpinService(WheelEligibility eligibility, WheelStateService stateService,
                            WheelSeriesService seriesService, WheelSpinRepository spinRepository,
                            RewardGrantService grantService, UserRepository userRepository, WheelConfigService config,
                            AuditService auditService, ObjectMapper mapper, WheelClock clock,
                            PlatformTransactionManager transactionManager) {
        this(eligibility, stateService, seriesService, spinRepository, grantService, userRepository, config,
                auditService, mapper, clock, transactionManager, new SecureRandom());
    }

    WheelSpinService(WheelEligibility eligibility, WheelStateService stateService, WheelSeriesService seriesService,
                     WheelSpinRepository spinRepository, RewardGrantService grantService,
                     UserRepository userRepository, WheelConfigService config, AuditService auditService,
                     ObjectMapper mapper, WheelClock clock, PlatformTransactionManager transactionManager,
                     RandomGenerator random) {
        this.eligibility = eligibility;
        this.stateService = stateService;
        this.seriesService = seriesService;
        this.spinRepository = spinRepository;
        this.grantService = grantService;
        this.userRepository = userRepository;
        this.config = config;
        this.auditService = auditService;
        this.mapper = mapper;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.random = random;
    }

    /**
     * Joue une chance, ou rend la réponse d'origine si la clé a déjà servi (même si la roue a fermé depuis).
     *
     * @throws YadonyBusinessException 403 {@code wheel-closed}, {@code wheel-age-required} ; 409
     *                                 {@code wheel-not-ready}, {@code wheel-monthly-cap}, {@code wheel-suspended},
     *                                 {@code wheel-key-conflict} (clé déjà jouée sur l'autre roue) ; 503
     *                                 {@code wheel-contact-unavailable}, aucune chance consommée
     */
    public WheelSpinResponse spin(String firebaseUid, WheelKind kind, UUID idempotencyKey) {
        UserEntity user = eligibility.user(firebaseUid);
        Optional<WheelSpinResponse> replay = replay(user.getId(), kind, idempotencyKey);
        if (replay.isPresent()) {
            return replay.get();
        }
        // Lecture Firebase possible : avant la transaction, jamais sous le verrou.
        WheelPlayer player = eligibility.playerStrict(user);
        return transaction.execute(status -> {
            // Compte supprimé ou bloqué depuis la lecture : relu sous le verrou.
            if (userRepository.lockForUpdate(player.userId()) == 0
                    || userRepository.findStatusById(player.userId()).orElse(null) != UserStatus.ACTIVE) {
                throw refused(WheelStatus.CLOSED);
            }
            return replay(player.userId(), kind, idempotencyKey).orElseGet(() -> play(player, kind, idempotencyKey));
        });
    }

    private Optional<WheelSpinResponse> replay(UUID userId, WheelKind kind, UUID idempotencyKey) {
        return spinRepository.findByUserIdAndIdempotencyKey(userId, idempotencyKey)
                .map(spin -> {
                    if (spin.getWheel() != kind) {
                        throw refused(HttpStatus.CONFLICT, "wheel-key-conflict");
                    }
                    return read(spin.getResponse());
                });
    }

    private WheelSpinResponse play(WheelPlayer player, WheelKind kind, UUID idempotencyKey) {
        LocalDateTime now = clock.now();
        UUID userId = player.userId();
        WheelConfigService.WheelVersion version = config.version(kind);
        WheelSettings settings = version.settings();
        WheelStatus gate = WheelEligibility.gate(player, settings, now);
        WheelView view = stateService.view(userId, kind, settings, gate,
                gate == WheelStatus.READY ? seriesService.refresh(userId, kind, settings, now) : List.of(), now);
        if (view.status() != WheelStatus.READY) {
            throw refused(view.status());
        }

        PrizeConfig prize = WheelDraw.draw(view.odds(), random);
        boolean won = prize != null;
        List<PrizeConfig> cells = WheelSegments.of(view.odds());
        int segment = WheelSegments.indexOf(cells, prize, random);
        seriesService.play(view.series(), won, settings, now);
        WheelSpinEntity spin = spinRepository.save(WheelSpinEntity.of(view.series(), idempotencyKey,
                version.versionId(), won ? grantService.snapshot(prize) : null, segment, now));
        WheelSpinResponse.Reward reward = won ? grant(player, kind, spin, prize, now) : null;

        WheelView after = stateService.view(userId, kind, settings, gate,
                seriesService.refresh(userId, kind, settings, now), now);
        WheelSpinResponse response = new WheelSpinResponse(spin.getId(), WheelStateService.prizes(cells), segment, won,
                won ? WheelStateService.prize(prize) : null, reward, stateService.toResponse(userId, after));
        spin.setResponse(write(response));
        return response;
    }

    private WheelSpinResponse.Reward grant(WheelPlayer player, WheelKind kind, WheelSpinEntity spin,
                                           PrizeConfig prize, LocalDateTime now) {
        if (prize.type() != PrizeType.FEE_CODE) {
            throw new IllegalStateException("Lot non distribuable : " + prize.type());
        }
        PromoCodeOrigin source = kind == WheelKind.GOLD ? PromoCodeOrigin.WHEEL_GOLD : PromoCodeOrigin.WHEEL;
        RewardGrantService.GrantedCode granted = grantService.grantCode(player.userId(), player.firstName(), source,
                spin.getId().toString(), prize, now);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("wheel", kind.path());
        payload.put("seriesId", spin.getSeriesId().toString());
        payload.put("configVersion", spin.getConfigVersion() == null ? null : spin.getConfigVersion().toString());
        payload.put("prizeType", prize.type().name());
        payload.put("feePercent", prize.percent());
        payload.put("code", granted.code());
        payload.put("grantId", granted.grant().getId().toString());
        auditService.log("REWARD_WHEEL_SPIN", spin.getId(), "WHEEL_WON", player.userId(), payload);
        return new WheelSpinResponse.Reward(granted.grant().getId(), granted.code(), prize.percent(),
                WheelClock.instant(granted.grant().getExpiresAt()));
    }

    private static YadonyBusinessException refused(WheelStatus status) {
        return switch (status) {
            case CLOSED -> refused(HttpStatus.FORBIDDEN, "wheel-closed");
            case AGE_REQUIRED -> refused(HttpStatus.FORBIDDEN, "wheel-age-required");
            case MONTHLY_CAP -> refused(HttpStatus.CONFLICT, "wheel-monthly-cap");
            case SUSPENDED -> refused(HttpStatus.CONFLICT, "wheel-suspended");
            case WAITING, LOCKED, READY -> refused(HttpStatus.CONFLICT, "wheel-not-ready");
        };
    }

    private static YadonyBusinessException refused(HttpStatus http, String code) {
        return YadonyBusinessException.localized(http, code, "problem." + code);
    }

    private String write(WheelSpinResponse response) {
        try {
            return mapper.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Réponse de tour non sérialisable", e);
        }
    }

    private WheelSpinResponse read(String response) {
        try {
            return mapper.readValue(response, WheelSpinResponse.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Réponse de tour illisible", e);
        }
    }
}
