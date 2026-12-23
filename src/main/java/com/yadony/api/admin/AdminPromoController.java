package com.yadony.api.admin;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoCodeStatus;
import com.yadony.api.promo.PromoCodeTarget;
import com.yadony.api.promo.dto.CreatePromoRequest;
import com.yadony.api.promo.dto.PromoCodeResponse;
import com.yadony.api.promo.dto.UpdatePromoRequest;
import com.yadony.api.promo.dto.UpdatePromoStatusRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/admin/promo-codes")
@PreAuthorize("hasRole('ADMIN') and hasAuthority('PROMO_MANAGE')")
public class AdminPromoController {

    private final PromoCodeRepository promoCodeRepository;
    private final AuditService auditService;
    private final UserRepository userRepository;

    /** Filtre de la liste : {@code REFERRAL} regroupe récompense et bienvenue, {@code WHEEL} les deux roues. */
    public enum OriginFilter { ADMIN, REFERRAL, WHEEL }

    public AdminPromoController(PromoCodeRepository promoCodeRepository,
                                AuditService auditService,
                                UserRepository userRepository) {
        this.promoCodeRepository = promoCodeRepository;
        this.auditService = auditService;
        this.userRepository = userRepository;
    }

    @PostMapping
    public ResponseEntity<PromoCodeResponse> create(@Valid @RequestBody CreatePromoRequest request) {
        if (promoCodeRepository.findByCode(request.code().toUpperCase()).isPresent()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "promo-code-exists", "problem.admin.promo-code-exists", String.valueOf(request.code().toUpperCase()));
        }

        PromoCodeEntity promo = new PromoCodeEntity();
        promo.setCode(request.code());
        promo.setRate(request.rate());
        promo.setTarget(request.target() != null ? request.target() : PromoCodeTarget.ANY);
        promo.setValidFrom(request.validFrom());
        promo.setValidTo(request.validTo());
        promo.setMaxRedemptions(request.maxRedemptions());
        promo.setPerUserLimit(request.perUserLimit() != null ? request.perUserLimit() : 1);
        promo.setStatus(PromoCodeStatus.ACTIVE);
        promo.setOrigin(PromoCodeOrigin.ADMIN);
        PromoCodeEntity saved = promoCodeRepository.save(promo);

        auditService.log("PROMO", saved.getId(), "PROMO_CODE_CREATED", adminId(),
                Map.of("code", saved.getCode(), "rate", saved.getRate().toPlainString()));

        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(saved));
    }

    @GetMapping
    public List<PromoCodeResponse> list(@RequestParam(required = false) OriginFilter origin) {
        List<PromoCodeEntity> codes = switch (origin) {
            case null -> promoCodeRepository.findAll();
            case ADMIN -> promoCodeRepository.findByOriginIn(List.of(PromoCodeOrigin.ADMIN));
            case REFERRAL -> promoCodeRepository.findByOriginIn(
                    List.of(PromoCodeOrigin.REFERRAL_REWARD, PromoCodeOrigin.REFERRAL_WELCOME));
            case WHEEL -> promoCodeRepository.findByOriginIn(
                    List.of(PromoCodeOrigin.WHEEL, PromoCodeOrigin.WHEEL_GOLD));
        };
        List<UUID> ownerIds = codes.stream().map(PromoCodeEntity::getOwnerUserId)
                .filter(Objects::nonNull).distinct().toList();
        Map<UUID, String> firstNames = new HashMap<>();
        if (!ownerIds.isEmpty()) {
            for (UserEntity u : userRepository.findAllById(ownerIds)) {
                firstNames.put(u.getId(), cleanFirstName(u));
            }
        }
        return codes.stream()
                .map(p -> toResponse(p, p.getOwnerUserId() == null ? null : firstNames.get(p.getOwnerUserId())))
                .toList();
    }

    @GetMapping("/{id}")
    public PromoCodeResponse get(@PathVariable UUID id) {
        return toResponse(findOrThrow(id));
    }

    @PutMapping("/{id}")
    public ResponseEntity<PromoCodeResponse> update(
            @PathVariable UUID id,
            @Valid @RequestBody UpdatePromoRequest request) {
        PromoCodeEntity promo = findOrThrow(id);
        assertEditable(promo);
        if (request.rate() != null)           promo.setRate(request.rate());
        if (request.target() != null)         promo.setTarget(request.target());
        if (request.validFrom() != null)      promo.setValidFrom(request.validFrom());
        if (request.validTo() != null)        promo.setValidTo(request.validTo());
        if (request.maxRedemptions() != null) promo.setMaxRedemptions(request.maxRedemptions());
        if (request.perUserLimit() != null)   promo.setPerUserLimit(request.perUserLimit());
        PromoCodeEntity saved = promoCodeRepository.save(promo);
        auditService.log("PROMO", id, "PROMO_CODE_UPDATED", adminId(),
                Map.of("fields", request.toString()));
        return ResponseEntity.ok(toResponse(saved));
    }

    @PutMapping("/{id}/status")
    public ResponseEntity<PromoCodeResponse> updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody UpdatePromoStatusRequest request) {
        PromoCodeEntity promo = findOrThrow(id);
        promo.setStatus(request.status());
        PromoCodeEntity saved = promoCodeRepository.save(promo);
        auditService.log("PROMO", id, "PROMO_CODE_STATUS_UPDATED", adminId(),
                Map.of("status", request.status().name()));
        return ResponseEntity.ok(toResponse(saved));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        PromoCodeEntity promo = findOrThrow(id);
        assertEditable(promo);
        promo.softDelete();
        promoCodeRepository.save(promo);
        auditService.log("PROMO", id, "PROMO_CODE_DELETED", adminId(), Map.of("code", promo.getCode()));
        return ResponseEntity.noContent().build();
    }

    private PromoCodeEntity findOrThrow(UUID id) {
        return promoCodeRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "promo-not-found", "problem.promo-not-found"));
    }

    private UUID adminId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getDetails() instanceof com.yadony.api.auth.UserEntity user) {
            return user.getId();
        }
        return null;
    }

    private void assertEditable(PromoCodeEntity promo) {
        if (promo.getOrigin() != PromoCodeOrigin.ADMIN) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "promo-code-readonly",
                    "problem.admin.promo-code-readonly");
        }
    }

    private static String cleanFirstName(UserEntity u) {
        String f = u.getFirstName();
        return f == null || f.isBlank() ? null : f.trim();
    }

    private PromoCodeResponse toResponse(PromoCodeEntity p) {
        String firstName = null;
        if (p.getOwnerUserId() != null) {
            firstName = userRepository.findById(p.getOwnerUserId()).map(AdminPromoController::cleanFirstName).orElse(null);
        }
        return toResponse(p, firstName);
    }

    private PromoCodeResponse toResponse(PromoCodeEntity p, String ownerFirstName) {
        return new PromoCodeResponse(
                p.getId(), p.getCode(), p.getRate(), p.getTarget(),
                p.getValidFrom(), p.getValidTo(), p.getMaxRedemptions(),
                p.getPerUserLimit(), p.getRedeemedCount(), p.getStatus(),
                p.getCreatedAt(), p.getOwnerUserId(), p.getDiscountKind(),
                p.getOrigin(), ownerFirstName);
    }
}
