package com.yadony.api.admin;

import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.rewards.ParisMonth;
import com.yadony.api.rewards.RewardBudgetService;
import com.yadony.api.rewards.RewardSettingsEntity;
import com.yadony.api.rewards.RewardSettingsService;
import com.yadony.api.rewards.RewardSpending;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("RewardBudgetAlertJob : une alerte par mois et par seuil")
class RewardBudgetAlertJobTest {

    private final RewardSettingsService settings = mock(RewardSettingsService.class);
    private final AdminRewardStatsService stats = mock(AdminRewardStatsService.class);
    private final AdminAlertRepository repository = mock(AdminAlertRepository.class);
    private final AdminAlertEscalator alerts = mock(AdminAlertEscalator.class);
    private final RewardBudgetService budgets = mock(RewardBudgetService.class);
    private final WheelConfigService wheels = mock(WheelConfigService.class);
    private final Clock clock = mock(Clock.class);
    private final RewardBudgetAlertJob job =
            new RewardBudgetAlertJob(settings, stats, repository, alerts, budgets, wheels, clock);
    private final RewardSettingsEntity row = RewardSettingsEntity.defaults();
    private static final UUID BID = UUID.randomUUID();
    /** Types d'alerte déjà levés, ouverts ou résolus. */
    private final Set<String> raised = new HashSet<>();

    @BeforeEach
    void setUp() {
        row.setMonthlyBudgetEur(new BigDecimal("200.00"));
        when(settings.get()).thenReturn(row);
        when(clock.instant()).thenReturn(Instant.parse("2027-01-10T12:00:00Z"));
        when(repository.existsByType(anyString())).thenAnswer(i -> raised.contains(i.<String>getArgument(0)));
        when(alerts.raiseOnce(anyString(), anyString(), any())).thenAnswer(i -> raised.add(i.getArgument(0)));
    }

    private void spent(String month, String amount) {
        when(stats.stats(null)).thenReturn(new RewardStatsResponse(month, row.getMonthlyBudgetEur(),
                new BigDecimal(amount), new BigDecimal(amount), BigDecimal.ZERO, 0, 0, 0, 0));
    }

    @Test
    @DisplayName("sous le seuil : aucune alerte")
    void belowThreshold_noAlert() {
        spent("2027-01", "159.99");
        job.run();
        assertThat(raised).isEmpty();
    }

    @Test
    @DisplayName("seuil atteint : une seule alerte, même si le job repasse et si l'alerte a été résolue")
    void thresholdReached_raisedOnce() {
        spent("2027-01", "160.00");
        job.run();
        job.run();
        verify(alerts, times(1)).raiseOnce(eq("reward-budget-threshold-2027-01-80"), contains("160.00"), any());
        assertThat(raised).containsExactly("reward-budget-threshold-2027-01-80");
    }

    @Test
    @DisplayName("budget dépassé : le seuil 100 a sa propre alerte ; un nouveau mois repart de zéro")
    void fullBudget_secondThreshold_thenNewMonth() {
        spent("2027-01", "160.00");
        job.run();
        spent("2027-01", "200.00");
        job.run();
        job.run();
        spent("2027-02", "170.00");
        job.run();
        assertThat(raised).containsExactlyInAnyOrder("reward-budget-threshold-2027-01-80",
                "reward-budget-threshold-2027-01-100", "reward-budget-threshold-2027-02-80");
        verify(alerts, times(3)).raiseOnce(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("seuil réglé à 100 : une seule alerte")
    void thresholdAt100_singleAlert() {
        row.setBudgetAlertPercent(100);
        spent("2027-01", "250.00");
        job.run();
        assertThat(raised).containsExactly("reward-budget-threshold-2027-01-100");
    }

    @Test
    @DisplayName("budget nul : aucun calcul, aucune alerte")
    void noBudget_noAlert() {
        row.setMonthlyBudgetEur(null);
        job.run();
        verifyNoInteractions(stats, alerts);
    }

    private void unknownSpending() {
        spent("2027-01", "10.00");
        when(wheels.offersWallet()).thenReturn(true);
        when(budgets.spending(new ParisMonth(YearMonth.of(2027, 1)))).thenReturn(new RewardSpending(BigDecimal.TEN,
                BigDecimal.ZERO, new RewardSpending.Failure(List.of(BID), new IllegalStateException("taux XAF absent"))));
    }

    @Test
    @DisplayName("dépense incalculable : une alerte par jour de Paris, même résolue entre deux passages")
    void unknownSpending_raisedOncePerParisDay() {
        unknownSpending();
        job.run();
        when(clock.instant()).thenReturn(Instant.parse("2027-01-10T22:59:00Z"));
        job.run();
        assertThat(raised).containsExactly("reward-spending-unknown-2027-01-10");
        verify(alerts, times(1)).raiseOnce(anyString(), contains("solde"),
                argThat(c -> BID.toString().equals(c.get("bids")) && c.get("cause").toString().contains("taux XAF absent")));

        // Minuit passé à Paris, pas encore en UTC.
        when(clock.instant()).thenReturn(Instant.parse("2027-01-10T23:00:00Z"));
        job.run();
        assertThat(raised).containsExactlyInAnyOrder("reward-spending-unknown-2027-01-10",
                "reward-spending-unknown-2027-01-11");
    }

    @Test
    @DisplayName("dépense incalculable sans budget réglé, ou sans lot en solde à fermer : aucune alerte")
    void unknownSpending_nothingClosed_noAlert() {
        unknownSpending();
        when(wheels.offersWallet()).thenReturn(false);
        job.run();
        row.setMonthlyBudgetEur(null);
        when(wheels.offersWallet()).thenReturn(true);
        job.run();
        verifyNoInteractions(alerts);
    }

    @Test
    @DisplayName("dépense connue : aucune alerte de dépense")
    void knownSpending_noAlert() {
        unknownSpending();
        when(budgets.spending(any())).thenReturn(new RewardSpending(BigDecimal.TEN, BigDecimal.ZERO, null));
        job.run();
        verifyNoInteractions(alerts);
    }

    @Test
    @DisplayName("une panne du calcul ne sort pas du job")
    void failure_isContained() {
        when(stats.stats(null)).thenThrow(new IllegalStateException("base indisponible"));
        assertThatCode(job::run).doesNotThrowAnyException();
        verifyNoInteractions(alerts);
    }
}
