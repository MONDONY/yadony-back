package com.yadony.api.travelerstatus;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.travelerstatus.dto.PublishingEligibilityResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PublishingLimitGateTest {

    @Mock PublishingEligibilityService eligibility;
    @Mock WeeklyTripCapService weeklyCap;

    private final UserEntity user = new UserEntity();

    private static final List<LocalDate> DATES = List.of(LocalDate.of(2026, 12, 9));

    private PublishingLimitGate gate(PublishingEligibilityReason reason, Integer limit) {
        when(eligibility.evaluateForPublishing(user, DATES)).thenReturn(new PublishingEligibilityResponse(
                reason == PublishingEligibilityReason.OK, reason, limit, limit == null ? 0 : limit,
                LocalDate.of(2026, 12, 1), null));
        return new PublishingLimitGate(eligibility, weeklyCap);
    }

    @Test
    void ok_neLevePas() {
        assertThatCode(() -> gate(PublishingEligibilityReason.OK, null).assertCanPublish(user, DATES))
                .doesNotThrowAnyException();
    }

    @Test
    void statusRequired_403_traveler_status_required() {
        assertThatThrownBy(() -> gate(PublishingEligibilityReason.STATUS_REQUIRED, 2).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("traveler-status-required");
                });
    }

    @Test
    void limitReached_403_monthly_limit_reached_avecLaDateDeReprise() {
        assertThatThrownBy(() -> gate(PublishingEligibilityReason.LIMIT_REACHED, 2).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("monthly-limit-reached");
                    assertThat(e.getMessage()).contains("2 trajets").contains("1er décembre 2026").doesNotContain("2026-12-01");
                });
    }

    @Test
    void limitReached_singulierPourUneLimiteDeUn() {
        assertThatThrownBy(() -> gate(PublishingEligibilityReason.LIMIT_REACHED, 1).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getMessage()).contains("1 trajet ").doesNotContain("1 trajets"));
    }

    @Test
    void gpProPending_403_gp_pro_pending() {
        assertThatThrownBy(() -> gate(PublishingEligibilityReason.GP_PRO_PENDING, 2).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("gp-pro-pending");
                });
    }

    @Test
    void weeklyLimitReached_403_weekly_limit_reached_avecLaLimiteEtLaDateDeRemiseAZero() {
        when(eligibility.evaluateForPublishing(user, DATES)).thenReturn(new PublishingEligibilityResponse(
                false, PublishingEligibilityReason.WEEKLY_LIMIT_REACHED, null, 1, LocalDate.of(2027, 1, 1), null,
                3, 3, LocalDate.of(2026, 12, 14)));

        assertThatThrownBy(() -> new PublishingLimitGate(eligibility, weeklyCap).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached");
                    assertThat(e.getMessage()).contains("3 trajets par semaine").contains("14 décembre 2026");
                });
    }

    @Test
    void weeklyLimitReached_singulierPourUnPlafondDeUn() {
        when(eligibility.evaluateForPublishing(user, DATES)).thenReturn(new PublishingEligibilityResponse(
                false, PublishingEligibilityReason.WEEKLY_LIMIT_REACHED, null, 0, LocalDate.of(2027, 1, 1), null,
                1, 1, LocalDate.of(2026, 12, 14)));

        assertThatThrownBy(() -> new PublishingLimitGate(eligibility, weeklyCap).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getMessage()).contains("1 trajet par semaine").doesNotContain("1 trajets"));
    }

    @Test
    void assertWeeklyRoom_plafondSeul_403_sansConsulterLaLimiteMensuelle() {
        when(weeklyCap.firstFullWeek(user, DATES))
                .thenReturn(java.util.Optional.of(new WeeklyTripCapService.WeekUsage(3, 3, LocalDate.of(2026, 12, 14))));

        assertThatThrownBy(() -> new PublishingLimitGate(eligibility, weeklyCap).assertWeeklyRoom(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached");
                    assertThat(e.getMessage()).contains("3 trajets par semaine").contains("14 décembre 2026");
                });
        org.mockito.Mockito.verifyNoInteractions(eligibility);
    }

    @Test
    void assertWeeklyRoom_semaineLibre_neLevePas() {
        when(weeklyCap.firstFullWeek(user, DATES)).thenReturn(java.util.Optional.empty());

        assertThatCode(() -> new PublishingLimitGate(eligibility, weeklyCap).assertWeeklyRoom(user, DATES))
                .doesNotThrowAnyException();
    }

    @Test
    void weeklyMessage_justeAussiQuandLaDemandeDepasseSansQueLaSemaineSoitPleine() {
        // 2 trajets dans la semaine, 2 étapes demandées : la limite n'est pas « atteinte », elle serait dépassée.
        when(eligibility.evaluateForPublishing(user, DATES)).thenReturn(new PublishingEligibilityResponse(
                false, PublishingEligibilityReason.WEEKLY_LIMIT_REACHED, null, 0, LocalDate.of(2027, 1, 1), null,
                3, 2, LocalDate.of(2026, 12, 14)));

        assertThatThrownBy(() -> new PublishingLimitGate(eligibility, weeklyCap).assertCanPublish(user, DATES))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> assertThat(e.getMessage())
                        .contains("dépasserait votre limite de 3 trajets par semaine").doesNotContain("atteint"));
    }
}
