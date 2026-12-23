package com.yadony.api.admin;

import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoRedemptionRepository;
import com.yadony.api.referral.ReferralInvitationRepository;
import com.yadony.api.rewards.ParisMonth;
import com.yadony.api.rewards.RewardBudgetService;
import com.yadony.api.rewards.RewardSettingsService;
import com.yadony.api.rewards.RewardSpending;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;

/**
 * Suivi mensuel des récompenses (page Récompenses de la console, alerte de budget). La dépense vient de
 * {@link RewardBudgetService}, la même que celle qui limite la roue ; les autres nombres sont ceux du parrainage.
 */
@Service
public class AdminRewardStatsService {

    private static final Logger log = LoggerFactory.getLogger(AdminRewardStatsService.class);
    private static final List<String> REFERRAL_ORIGINS = List.of("REFERRAL_REWARD", "REFERRAL_WELCOME");

    private final RewardSettingsService settings;
    private final RewardBudgetService budget;
    private final PromoCodeRepository promoCodes;
    private final PromoRedemptionRepository redemptions;
    private final ReferralInvitationRepository invitations;

    public AdminRewardStatsService(RewardSettingsService settings, RewardBudgetService budget,
                                   PromoCodeRepository promoCodes, PromoRedemptionRepository redemptions,
                                   ReferralInvitationRepository invitations) {
        this.settings = settings;
        this.budget = budget;
        this.promoCodes = promoCodes;
        this.redemptions = redemptions;
        this.invitations = invitations;
    }

    /** Suivi du mois calendaire {@code month}, heure de Paris ; {@code null} = le mois en cours. */
    public RewardStatsResponse stats(YearMonth month) {
        ParisMonth m = month != null ? new ParisMonth(month) : ParisMonth.current();
        LocalDateTime from = m.startUtc();
        LocalDateTime to = m.endUtc();
        RewardSpending spending = budget.spending(m);
        if (!spending.complete()) {
            log.warn("Suivi des récompenses {} : {} colis incalculables, dépense sous-estimée", m.month(),
                    spending.failure().bidIds().size(), spending.failure().cause());
        }
        return new RewardStatsResponse(m.month().toString(), settings.get().getMonthlyBudgetEur(),
                spending.total(), spending.walletGranted(), spending.waivedFees(),
                (int) promoCodes.countReferralCodesCreated(from, to),
                (int) redemptions.countActiveRedemptions(REFERRAL_ORIGINS, from, to),
                (int) invitations.countRefereesSignedUp(from, to),
                (int) invitations.countFirstDeliveries(from, to));
    }
}
