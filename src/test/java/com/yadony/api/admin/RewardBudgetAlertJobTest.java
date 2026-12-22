package com.yadony.api.admin;

import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.rewards.RewardSettingsEntity;
import com.yadony.api.rewards.RewardSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
    private final RewardBudgetAlertJob job = new RewardBudgetAlertJob(settings, stats, repository, alerts);
    private final RewardSettingsEntity row = RewardSettingsEntity.defaults();
    /** Types d'alerte déjà levés, ouverts ou résolus. */
    private final Set<String> raised = new HashSet<>();

    @BeforeEach
    void setUp() {
        row.setMonthlyBudgetEur(new BigDecimal("200.00"));
        when(settings.get()).thenReturn(row);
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

    @Test
    @DisplayName("une panne du calcul ne sort pas du job")
    void failure_isContained() {
        when(stats.stats(null)).thenThrow(new IllegalStateException("base indisponible"));
        assertThatCode(job::run).doesNotThrowAnyException();
        verifyNoInteractions(alerts);
    }
}
