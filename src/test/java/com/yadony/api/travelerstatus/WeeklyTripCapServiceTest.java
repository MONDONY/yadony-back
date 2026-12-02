package com.yadony.api.travelerstatus;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.CompanyPolicy;
import com.yadony.api.matching.AnnouncementRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WeeklyTripCapServiceTest {

    /** Semaine du lundi 7 au dimanche 13 décembre 2026 ; la suivante commence le lundi 14. */
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);
    private static final LocalDate WEDNESDAY = MONDAY.plusDays(2);
    private static final LocalDate SUNDAY = MONDAY.plusDays(6);
    private static final LocalDate NEXT_MONDAY = MONDAY.plusWeeks(1);

    /** Samedi 28 novembre 2026, 10:00 UTC (11:00 à Paris). */
    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class));

    private UserEntity traveler;

    @BeforeEach
    void setUp() {
        traveler = new UserEntity();
        ReflectionTestUtils.setField(traveler, "id", UUID.randomUUID());
        when(users.findByIdForUpdate(traveler.getId())).thenReturn(Optional.of(traveler));
    }

    private static WeeklyTripCapService service(AnnouncementRepository announcements, UserRepository users,
                                                CompanyPolicy policy, boolean enabled, LocalDate startsOn,
                                                Instant now) {
        return new WeeklyTripCapService(announcements, users, policy,
                new WeeklyCapProperties(enabled, 3, startsOn), Clock.fixed(now, ZoneOffset.UTC));
    }

    private WeeklyTripCapService active() {
        return service(announcements, users, policy, true, LocalDate.of(2000, 1, 1), NOW);
    }

    private void used(LocalDate monday, long n) {
        when(announcements.countCreatedOrCarriedByDepartureDate(traveler.getId(), monday, monday.plusDays(6)))
                .thenReturn(n);
    }

    private static void assertWeeklyRefusal(Runnable call, String... detailParts) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached");
            assertThat(e.getMessage()).contains(detailParts);
        });
    }

    @Test
    void fourth_trip_in_same_week_is_refused() {
        WeeklyTripCapService service = active();
        used(MONDAY, 3);

        assertWeeklyRefusal(() -> service.assertCanTake(traveler, List.of(WEDNESDAY)),
                "3 trajets", "14 décembre 2026");
        Optional<WeeklyTripCapService.WeekUsage> full = service.firstFullWeek(traveler, List.of(WEDNESDAY));
        assertThat(full).contains(new WeeklyTripCapService.WeekUsage(3, 3, NEXT_MONDAY));

        // Verrou de la ligne AVANT le comptage : deux créations simultanées ne passent pas toutes les deux à 3.
        InOrder order = inOrder(users, announcements);
        order.verify(users).findByIdForUpdate(traveler.getId());
        order.verify(announcements).countCreatedOrCarriedByDepartureDate(traveler.getId(), MONDAY, SUNDAY);
    }

    @Test
    void third_trip_passes_and_each_leg_counts_as_one_trip() {
        WeeklyTripCapService service = active();
        used(MONDAY, 2);
        used(NEXT_MONDAY, 2);

        assertThatCode(() -> service.assertCanTake(traveler, List.of(WEDNESDAY))).doesNotThrowAnyException();
        // Deux étapes dans la même semaine : 2 + 2 > 3.
        assertWeeklyRefusal(() -> service.assertCanTake(traveler, List.of(WEDNESDAY, SUNDAY)), "3 trajets");
        // Une étape par semaine : 2 + 1 dans chacune.
        assertThatCode(() -> service.assertCanTake(traveler, List.of(SUNDAY, NEXT_MONDAY)))
                .doesNotThrowAnyException();
    }

    @Test
    void the_refusal_names_the_first_full_week() {
        WeeklyTripCapService service = active();
        used(MONDAY, 1);
        used(NEXT_MONDAY, 3);

        assertThat(service.firstFullWeek(traveler, List.of(WEDNESDAY, NEXT_MONDAY.plusDays(1))))
                .contains(new WeeklyTripCapService.WeekUsage(3, 3, NEXT_MONDAY.plusWeeks(1)));
    }

    @Test
    void company_creator_is_exempt() {
        WeeklyTripCapService service = active();
        traveler.setGpPro(true);
        traveler.setBusinessName("Acme Transit");
        traveler.setBusinessCountry("SN");
        used(MONDAY, 12);

        assertThatCode(() -> service.assertCanTake(traveler, List.of(WEDNESDAY))).doesNotThrowAnyException();
        assertThat(service.appliesTo(traveler)).isFalse();
        // Aucun verrou ni comptage pour une société.
        verifyNoInteractions(announcements);
        verify(users, never()).findByIdForUpdate(any());
    }

    @Test
    void gp_pro_without_business_name_is_not_a_company_and_stays_capped() {
        WeeklyTripCapService service = active();
        traveler.setGpPro(true);
        used(MONDAY, 3);

        assertWeeklyRefusal(() -> service.assertCanTake(traveler, List.of(WEDNESDAY)), "3 trajets");
    }

    @Test
    void carried_trips_count_for_the_carrier() {
        // Le comptage lit le créateur ET le porteur (traveler_id OU carrier_id) : un trajet porté pour une société
        // occupe la même place qu'un trajet créé. Prouvé en base dans WeeklyTripCapPostgresIT ; ici, la semaine
        // entière (lundi au dimanche inclus) est demandée pour la personne, quel que soit son rôle sur le trajet.
        WeeklyTripCapService service = active();
        used(MONDAY, 3);

        assertThat(service.usedInWeekOf(traveler.getId(), SUNDAY)).isEqualTo(3);
        verify(announcements).countCreatedOrCarriedByDepartureDate(traveler.getId(), MONDAY, SUNDAY);
        assertWeeklyRefusal(() -> service.assertCanTake(traveler, List.of(MONDAY)), "3 trajets");
    }

    @Test
    void week_boundary_sunday_2330_paris_stays_in_that_week() {
        // Départ dimanche 13 décembre à 23:30 heure de Paris (22:30 UTC) : sa date de départ est le dimanche, il
        // tombe dans la semaine du 7 au 13, jamais dans la suivante, quel que soit le décalage UTC.
        used(MONDAY, 3);
        used(NEXT_MONDAY, 0);
        WeeklyTripCapService service = active();
        assertWeeklyRefusal(() -> service.assertCanTake(traveler, List.of(SUNDAY)), "14 décembre 2026");

        // « Aujourd'hui » à dimanche 23:30 Paris (22:30 UTC) : encore la semaine du 7 au 13.
        WeeklyTripCapService atSunday2330 = service(announcements, users, policy, true, LocalDate.of(2000, 1, 1),
                Instant.parse("2026-12-13T22:30:00Z"));
        assertThat(atSunday2330.today()).isEqualTo(SUNDAY);
        assertThat(atSunday2330.currentWeek(traveler))
                .contains(new WeeklyTripCapService.WeekUsage(3, 3, NEXT_MONDAY));
    }

    @Test
    void monday_0000_paris_starts_new_week() {
        // Départ lundi 14 décembre à 00:00 heure de Paris (dimanche 23:00 UTC) : nouvelle semaine, place libre.
        used(MONDAY, 3);
        used(NEXT_MONDAY, 0);
        WeeklyTripCapService service = active();
        assertThatCode(() -> service.assertCanTake(traveler, List.of(NEXT_MONDAY))).doesNotThrowAnyException();

        // « Aujourd'hui » à lundi 00:00 Paris (dimanche 23:00 UTC) : déjà la semaine du 14, et le plafond dont
        // la date de début est ce lundi est actif alors qu'il est encore dimanche en UTC.
        WeeklyTripCapService atMondayMidnight = service(announcements, users, policy, true, NEXT_MONDAY,
                Instant.parse("2026-12-13T23:00:00Z"));
        assertThat(atMondayMidnight.today()).isEqualTo(NEXT_MONDAY);
        assertThat(atMondayMidnight.isActive()).isTrue();
        assertThat(atMondayMidnight.currentWeek(traveler))
                .contains(new WeeklyTripCapService.WeekUsage(3, 0, NEXT_MONDAY.plusWeeks(1)));
        // Une minute plus tôt (dimanche 23:59 Paris), pas encore actif.
        WeeklyTripCapService atSunday2359 = service(announcements, users, policy, true, NEXT_MONDAY,
                Instant.parse("2026-12-13T22:59:00Z"));
        assertThat(atSunday2359.isActive()).isFalse();
    }

    @Test
    void disabled_flag_allows_everything() {
        WeeklyTripCapService service = service(announcements, users, policy, false, LocalDate.of(2000, 1, 1), NOW);
        used(MONDAY, 9);

        assertThatCode(() -> service.assertCanTake(traveler, List.of(WEDNESDAY))).doesNotThrowAnyException();
        assertThat(service.isActive()).isFalse();
        assertThat(service.currentWeek(traveler)).isEmpty();
        verifyNoInteractions(announcements);
        verify(users, never()).findByIdForUpdate(any());
    }

    @Test
    void before_starts_on_allows_everything() {
        // Aujourd'hui samedi 28 novembre à Paris ; le plafond commence le lundi 30.
        WeeklyTripCapService service = service(announcements, users, policy, true, LocalDate.of(2026, 11, 30), NOW);
        used(MONDAY, 9);

        assertThatCode(() -> service.assertCanTake(traveler, List.of(WEDNESDAY))).doesNotThrowAnyException();
        assertThat(service.isActive()).isFalse();
        verifyNoInteractions(announcements);

        // Sans date de début, jamais actif, même allumé.
        assertThat(service(announcements, users, policy, true, null, NOW).isActive()).isFalse();
        // Le jour même de la date de début, actif.
        assertThat(service(announcements, users, policy, true, LocalDate.of(2026, 11, 28), NOW).isActive()).isTrue();
    }

    @Test
    void trips_already_published_are_never_affected() {
        // 5 trajets publiés dans la semaine avant l'activation : rien n'est écrit, rien n'est annulé ; seule une
        // NOUVELLE création ou association dans cette semaine est refusée. Les autres semaines restent libres.
        WeeklyTripCapService service = active();
        used(MONDAY, 5);
        used(NEXT_MONDAY, 0);

        assertThatCode(() -> service.assertCanTake(traveler, List.of(NEXT_MONDAY))).doesNotThrowAnyException();
        assertThatCode(() -> service.assertCanTake(traveler, List.of())).doesNotThrowAnyException();
        assertWeeklyRefusal(() -> service.assertCanTake(traveler, List.of(WEDNESDAY)), "3 trajets");
        assertThat(service.usedInWeekOf(traveler.getId(), WEDNESDAY)).isEqualTo(5);

        // Lecture seule : uniquement des comptages, jamais d'écriture sur les trajets.
        verify(announcements, never()).save(any());
        verify(announcements, never()).assignCarrier(any(), any());
        verify(announcements, never()).saveAll(any());
    }

    @Test
    void no_date_takes_no_place_and_takes_no_lock() {
        WeeklyTripCapService service = active();

        assertThatCode(() -> service.assertCanTake(traveler, List.of())).doesNotThrowAnyException();
        assertThatCode(() -> service.assertCanTake(traveler, Arrays.asList((LocalDate) null)))
                .doesNotThrowAnyException();
        assertThatCode(() -> service.assertCanTake(null, List.of(WEDNESDAY))).doesNotThrowAnyException();
        verifyNoInteractions(announcements);
        verify(users, never()).findByIdForUpdate(eq(traveler.getId()));
    }

    @Test
    void limit_of_one_uses_the_singular() {
        WeeklyTripCapService service = new WeeklyTripCapService(announcements, users, policy,
                new WeeklyCapProperties(true, 1, LocalDate.of(2000, 1, 1)), Clock.fixed(NOW, ZoneOffset.UTC));
        used(MONDAY, 1);

        assertThatThrownBy(() -> service.assertCanTake(traveler, List.of(WEDNESDAY)))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getMessage()).contains("1 trajet ").doesNotContain("1 trajets"));
    }
}
