package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.dto.RewardSettingsRequest;
import com.yadony.api.admin.dto.RewardSettingsResponse;
import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.rewards.RewardSettingsService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.YearMonth;

/** Récompenses de parrainage : réglages (validés et audités par {@link RewardSettingsService}) et suivi mensuel. */
@RestController
@RequestMapping("/admin/rewards")
@PreAuthorize("hasRole('ADMIN') and hasAuthority('REWARD_MANAGE')")
public class AdminRewardController {

    private final RewardSettingsService settings;
    private final AdminRewardStatsService stats;

    public AdminRewardController(RewardSettingsService settings, AdminRewardStatsService stats) {
        this.settings = settings;
        this.stats = stats;
    }

    @GetMapping("/settings")
    public RewardSettingsResponse settings() {
        return RewardSettingsResponse.from(settings.get());
    }

    /** Remplace tous les réglages ; 422 {@code reward-settings-invalid} avec le champ refusé. */
    @PutMapping("/settings")
    public RewardSettingsResponse updateSettings(@RequestBody RewardSettingsRequest request,
                                                 Authentication authentication) {
        return RewardSettingsResponse.from(
                settings.update(request.toUpdate(), AdminPrincipal.requireAdminId(authentication)));
    }

    /** Suivi d'un mois ({@code 2027-01}), le mois en cours à Paris par défaut ; 400 si le mois est illisible. */
    @GetMapping("/stats")
    public RewardStatsResponse stats(@RequestParam(required = false) YearMonth month) {
        return stats.stats(month);
    }
}
