package com.yadony.api.admin;

import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.rewards.RewardSettingsEntity;
import com.yadony.api.rewards.RewardSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Prévient l'équipe quand les récompenses du mois atteignent le seuil réglé, puis 100 % du budget. Une alerte
 * par mois et par seuil ({@code reward-budget-threshold-2027-01-80}), même si la première a été résolue. Le
 * budget ne bloque aucune récompense de parrainage ; la roue, elle, n'offre plus un solde plus grand que le reste.
 */
@Component
public class RewardBudgetAlertJob {

    private static final Logger log = LoggerFactory.getLogger(RewardBudgetAlertJob.class);

    static final String ALERT_PREFIX = AdminAlertService.PREFIXE_BUDGET_RECOMPENSES;
    private static final int FULL_BUDGET = 100;

    private final RewardSettingsService settings;
    private final AdminRewardStatsService stats;
    private final AdminAlertRepository alertRepository;
    private final AdminAlertEscalator alerts;

    public RewardBudgetAlertJob(RewardSettingsService settings, AdminRewardStatsService stats,
                                AdminAlertRepository alertRepository, AdminAlertEscalator alerts) {
        this.settings = settings;
        this.stats = stats;
        this.alertRepository = alertRepository;
        this.alerts = alerts;
    }

    @Scheduled(cron = "${yadony.rewards.budget-alert-cron:0 25 * * * *}")
    public void run() {
        try {
            checkBudget();
        } catch (RuntimeException e) {
            log.error("Contrôle du budget des récompenses en échec", e);
        }
    }

    private void checkBudget() {
        RewardSettingsEntity row = settings.get();
        BigDecimal budget = row.getMonthlyBudgetEur();
        if (budget == null) {
            return;
        }
        RewardStatsResponse month = stats.stats(null);
        BigDecimal spentTimes100 = month.spentEur().movePointRight(2);
        // Ensemble trié : un seuil réglé à 100 ne donne qu'une alerte.
        for (int threshold : new TreeSet<>(List.of(row.getBudgetAlertPercent(), FULL_BUDGET))) {
            if (spentTimes100.compareTo(budget.multiply(BigDecimal.valueOf(threshold))) >= 0) {
                raise(month, budget, threshold);
            }
        }
    }

    private void raise(RewardStatsResponse month, BigDecimal budget, int threshold) {
        String type = ALERT_PREFIX + month.month() + "-" + threshold;
        // raiseOnce ne regarde que les alertes ouvertes : résolue, elle repartirait à l'heure suivante.
        if (alertRepository.existsByType(type)) {
            return;
        }
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("month", month.month());
        context.put("thresholdPercent", threshold);
        context.put("spentEur", month.spentEur().toPlainString());
        context.put("budgetEur", budget.toPlainString());
        alerts.raiseOnce(type, "Récompenses (parrainage et roue) : " + month.spentEur().toPlainString() + " € utilisés sur "
                + budget.toPlainString() + " € en " + month.month() + ", seuil de " + threshold
                + " % atteint. Le parrainage continue ; la roue ne donne plus de solde au-delà du budget.", context);
    }
}
