package com.yadony.api.admin;

import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.rewards.ParisMonth;
import com.yadony.api.rewards.RewardBudgetService;
import com.yadony.api.rewards.RewardSettingsEntity;
import com.yadony.api.rewards.RewardSettingsService;
import com.yadony.api.rewards.RewardSpending;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Prévient l'équipe quand les récompenses du mois atteignent le seuil réglé, puis 100 % du budget. Une alerte
 * par mois et par seuil ({@code reward-budget-threshold-2027-01-80}), même si la première a été résolue. Le
 * budget ne bloque aucune récompense de parrainage ; la roue, elle, n'offre plus un solde plus grand que le reste.
 *
 * <p>Dépense incalculable (taux de change absent) : la roue n'offre plus de solde. Une alerte par jour de Paris le dit
 * ({@code reward-spending-unknown-2027-01-10}), si un lot en solde est ainsi fermé.
 */
@Component
public class RewardBudgetAlertJob {

    private static final Logger log = LoggerFactory.getLogger(RewardBudgetAlertJob.class);

    static final String ALERT_PREFIX = AdminAlertService.PREFIXE_BUDGET_RECOMPENSES;
    private static final int FULL_BUDGET = 100;
    private static final int MAX_BIDS = 20;

    private final RewardSettingsService settings;
    private final AdminRewardStatsService stats;
    private final AdminAlertRepository alertRepository;
    private final AdminAlertEscalator alerts;
    private final RewardBudgetService budgets;
    private final WheelConfigService wheels;
    private final Clock clock;

    public RewardBudgetAlertJob(RewardSettingsService settings, AdminRewardStatsService stats,
                                AdminAlertRepository alertRepository, AdminAlertEscalator alerts,
                                RewardBudgetService budgets, WheelConfigService wheels, Clock clock) {
        this.settings = settings;
        this.stats = stats;
        this.alertRepository = alertRepository;
        this.alerts = alerts;
        this.budgets = budgets;
        this.wheels = wheels;
        this.clock = clock;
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
        checkSpendingKnown();
        RewardStatsResponse month = stats.stats(null);
        BigDecimal spentTimes100 = month.spentEur().movePointRight(2);
        // Ensemble trié : un seuil réglé à 100 ne donne qu'une alerte.
        for (int threshold : new TreeSet<>(List.of(row.getBudgetAlertPercent(), FULL_BUDGET))) {
            if (spentTimes100.compareTo(budget.multiply(BigDecimal.valueOf(threshold))) >= 0) {
                raise(month, budget, threshold);
            }
        }
    }

    private void checkSpendingKnown() {
        if (!wheels.offersWallet()) {
            return;
        }
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneId.of("Europe/Paris"));
        RewardSpending.Failure failure = budgets.spending(new ParisMonth(YearMonth.from(today))).failure();
        String type = AdminAlertService.PREFIXE_DEPENSE_RECOMPENSES_INCONNUE + today;
        if (failure == null || alertRepository.existsByType(type)) {
            return;
        }
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("bidCount", failure.bidIds().size());
        context.put("bids", failure.bidIds().stream().limit(MAX_BIDS).map(UUID::toString)
                .collect(Collectors.joining(",")));
        context.put("cause", String.valueOf(failure.cause()));
        alerts.raiseOnce(type, "Récompenses : dépense du mois incalculable (" + failure.bidIds().size()
                + " colis, souvent un taux de change absent). La roue ne donne plus de solde tant que c'est le cas ; "
                + "les codes et le parrainage continuent.", context);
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
