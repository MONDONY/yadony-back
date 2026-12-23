package com.yadony.api.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.dto.AdminWheelsResponse;
import com.yadony.api.common.YadonyNotFoundException;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelSection;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Réglages de la roue de récompenses : lecture des six sections et remplacement d'une section à la fois.
 * Bornes, versions et audit avant/après sont dans {@link WheelConfigService}.
 */
@RestController
@RequestMapping("/admin/rewards/wheels")
@PreAuthorize("hasRole('ADMIN') and hasAuthority('REWARD_MANAGE')")
public class AdminWheelController {

    private final WheelConfigService config;

    public AdminWheelController(WheelConfigService config) {
        this.config = config;
    }

    @GetMapping
    public AdminWheelsResponse wheels() {
        return new AdminWheelsResponse(config.normal(), config.gold(), config.objectives(), config.goldSources(),
                config.countries(), config.display());
    }

    /**
     * Remplace une section ({@code normal}, {@code gold}, {@code objectives}, {@code gold-sources},
     * {@code countries}, {@code display}) et rend la section enregistrée ; 422 {@code reward-settings-invalid}
     * avec le chemin du champ refusé, 404 pour une section inconnue.
     */
    @PutMapping("/{section}")
    public Object update(@PathVariable String section, @RequestBody JsonNode body, Authentication authentication) {
        WheelSection target = WheelSection.fromPath(section)
                .orElseThrow(() -> new YadonyNotFoundException("Wheel section not found: " + section));
        return config.update(target, config.parse(target, body), AdminPrincipal.requireAdminId(authentication));
    }
}
