package com.yadony.api.travelerstatus;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.gppro.GpProApplicationEntity;
import com.yadony.api.gppro.GpProApplicationRepository;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.travelerstatus.dto.PublishingEligibilityResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PublishingEligibilityServiceTest {

    /** 15 novembre 2026 : le mois suivant commence le 1er décembre. */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-15T10:00:00Z"), ZoneId.of("UTC"));

    @Mock AnnouncementRepository announcements;
    @Mock GpProApplicationRepository applications;
    @Mock UserRepository users;

    PublishingEligibilityService service;
    UserEntity user;
    UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new PublishingEligibilityService(announcements, applications, users, weeklyCap(false), CLOCK);
        user = new UserEntity();
        ReflectionTestUtils.setField(user, "id", userId);
        used(0);
        when(applications.findFirstByUserIdAndStatusIn(eq(userId), any())).thenReturn(Optional.empty());
    }

    private void used(long n) {
        when(announcements.countPublishedInPeriod(eq(userId), any(), any())).thenReturn(n);
        when(users.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
    }

    /** Un départ dans la semaine du lundi 7 au dimanche 13 décembre 2026. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 9);

    /** {@code n} départs, chacun dans sa propre semaine : seule la limite mensuelle compte. */
    private static List<LocalDate> days(int n) {
        return java.util.stream.IntStream.range(0, n).mapToObj(i -> DAY.plusWeeks(i)).toList();
    }

    private WeeklyTripCapService weeklyCap(boolean enabled) {
        return new WeeklyTripCapService(announcements, users, new com.yadony.api.company.CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class)),
                new WeeklyCapProperties(enabled, 3, LocalDate.of(2000, 1, 1)), CLOCK);
    }

    private void usedThisWeek(long n) {
        when(announcements.countCreatedOrCarriedByDepartureDate(userId, LocalDate.of(2026, 12, 7),
                LocalDate.of(2026, 12, 13))).thenReturn(n);
    }

    // ── Plafond hebdomadaire et limite mensuelle ──

    @Test
    void monthly_and_weekly_most_restrictive_wins_and_names_the_limit() {
        service = new PublishingEligibilityService(announcements, applications, users, weeklyCap(true), CLOCK);
        user.setTravelerStatus(TravelerStatus.INDIVIDUAL);

        // Seule la semaine est pleine : refus hebdomadaire, avec la limite, le compte et la date de remise à zéro.
        user.setMonthlyTripLimit(10);
        used(2);
        usedThisWeek(3);
        PublishingEligibilityResponse weekly = service.evaluateForPublishing(user, List.of(DAY));
        assertThat(weekly.allowed()).isFalse();
        assertThat(weekly.reason()).isEqualTo(PublishingEligibilityReason.WEEKLY_LIMIT_REACHED);
        assertThat(weekly.weeklyLimit()).isEqualTo(3);
        assertThat(weekly.weeklyUsed()).isEqualTo(3);
        assertThat(weekly.weeklyResetsOn()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(weekly.limit()).isEqualTo(10);

        // Les deux sont pleines : la limite mensuelle gagne (elle bloque quelle que soit la date choisie, la
        // semaine seulement pour ce départ) et c'est elle que nomme le refus.
        user.setMonthlyTripLimit(2);
        PublishingEligibilityResponse both = service.evaluateForPublishing(user, List.of(DAY));
        assertThat(both.reason()).isEqualTo(PublishingEligibilityReason.LIMIT_REACHED);

        // Seul le mois est plein : refus mensuel.
        usedThisWeek(0);
        assertThat(service.evaluateForPublishing(user, List.of(DAY)).reason())
                .isEqualTo(PublishingEligibilityReason.LIMIT_REACHED);

        // Aucune des deux : OK.
        user.setMonthlyTripLimit(null);
        PublishingEligibilityResponse ok = service.evaluateForPublishing(user, List.of(DAY));
        assertThat(ok.reason()).isEqualTo(PublishingEligibilityReason.OK);
        assertThat(ok.weeklyLimit()).isNull();
    }

    @Test
    void weekly_cap_locks_the_row_even_without_a_monthly_limit() {
        service = new PublishingEligibilityService(announcements, applications, users, weeklyCap(true), CLOCK);
        usedThisWeek(2);

        assertThat(service.evaluateForPublishing(user, List.of(DAY)).reason())
                .isEqualTo(PublishingEligibilityReason.OK);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(users, announcements);
        order.verify(users).findByIdForUpdate(userId);
        order.verify(announcements).countCreatedOrCarriedByDepartureDate(eq(userId), any(), any());
    }

    @Test
    void no_departure_date_counts_one_trip_for_the_month_and_none_for_the_week() {
        service = new PublishingEligibilityService(announcements, applications, users, weeklyCap(true), CLOCK);
        user.setMonthlyTripLimit(2);
        user.setTravelerStatus(TravelerStatus.INDIVIDUAL);
        used(1);

        assertThat(service.evaluateForPublishing(user, List.of()).reason()).isEqualTo(PublishingEligibilityReason.OK);
        used(2);
        assertThat(service.evaluateForPublishing(user, List.of()).reason())
                .isEqualTo(PublishingEligibilityReason.LIMIT_REACHED);
        org.mockito.Mockito.verify(announcements, org.mockito.Mockito.never())
                .countCreatedOrCarriedByDepartureDate(any(), any(), any());
    }

    @Test
    void screen_shows_the_current_week_without_refusing_and_without_lock() {
        // Samedi 28 novembre 2026 : semaine du 23 au 29, remise à zéro le lundi 30.
        Clock saturday = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneId.of("UTC"));
        service = new PublishingEligibilityService(announcements, applications, users,
                new WeeklyTripCapService(announcements, users, new com.yadony.api.company.CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class)),
                        new WeeklyCapProperties(true, 3, LocalDate.of(2000, 1, 1)), saturday), saturday);
        when(announcements.countCreatedOrCarriedByDepartureDate(userId, LocalDate.of(2026, 11, 23),
                LocalDate.of(2026, 11, 29))).thenReturn(3L);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.OK);
        assertThat(r.weeklyLimit()).isEqualTo(3);
        assertThat(r.weeklyUsed()).isEqualTo(3);
        assertThat(r.weeklyResetsOn()).isEqualTo(LocalDate.of(2026, 11, 30));
        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).findByIdForUpdate(any());
    }

    @Test
    void screen_without_weekly_cap_leaves_the_weekly_fields_empty() {
        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.weeklyLimit()).isNull();
        assertThat(r.weeklyUsed()).isNull();
        assertThat(r.weeklyResetsOn()).isNull();
    }

    @Test
    void limiteNulle_toujoursOk_memeTresAuDessus() {
        used(500);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.allowed()).isTrue();
        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.OK);
        assertThat(r.limit()).isNull();
        assertThat(r.used()).isEqualTo(500);
    }

    @Test
    void gpProValide_neJamaisLimite_memeAvecUneLimiteSaisieEtAtteinte() {
        user.setGpPro(true);
        user.setMonthlyTripLimit(2);
        user.setTravelerStatus(TravelerStatus.PROFESSIONAL);
        used(7);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.allowed()).isTrue();
        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.OK);
        assertThat(r.limit()).isNull();
        assertThat(r.used()).isEqualTo(7);
    }

    @Test
    void sousLaLimite_ok_avecLaLimiteRenvoyee() {
        user.setMonthlyTripLimit(3);
        used(2);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.allowed()).isTrue();
        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.OK);
        assertThat(r.limit()).isEqualTo(3);
        assertThat(r.used()).isEqualTo(2);
    }

    @Test
    void limiteAtteinte_particulier_limitReached() {
        user.setMonthlyTripLimit(3);
        user.setTravelerStatus(TravelerStatus.INDIVIDUAL);
        used(3);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.allowed()).isFalse();
        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.LIMIT_REACHED);
        assertThat(r.limit()).isEqualTo(3);
        assertThat(r.used()).isEqualTo(3);
        assertThat(r.travelerStatus()).isEqualTo(TravelerStatus.INDIVIDUAL);
    }

    @Test
    void limiteAtteinte_sansStatut_statusRequired_pasLimitReached() {
        user.setMonthlyTripLimit(1);
        used(4);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.allowed()).isFalse();
        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.STATUS_REQUIRED);
        assertThat(r.travelerStatus()).isNull();
    }

    @Test
    void limiteAtteinte_demandeGpProEnAttente_gpProPending_memeSansStatut() {
        user.setMonthlyTripLimit(1);
        used(1);
        when(applications.findFirstByUserIdAndStatusIn(eq(userId), any()))
                .thenReturn(Optional.of(new GpProApplicationEntity()));

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.allowed()).isFalse();
        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.GP_PRO_PENDING);
    }

    @Test
    void demandeEnAttenteMaisSousLaLimite_ok() {
        user.setMonthlyTripLimit(5);
        used(1);
        when(applications.findFirstByUserIdAndStatusIn(eq(userId), any()))
                .thenReturn(Optional.of(new GpProApplicationEntity()));

        assertThat(service.evaluate(user).reason()).isEqualTo(PublishingEligibilityReason.OK);
    }

    @Test
    void resetsOn_premierJourDuMoisSuivant_etFenetreDuMoisCivilCourant() {
        user.setMonthlyTripLimit(2);

        PublishingEligibilityResponse r = service.evaluate(user);

        assertThat(r.resetsOn()).isEqualTo(LocalDate.of(2026, 12, 1));
        ArgumentCaptor<LocalDateTime> from = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> to = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(announcements).countPublishedInPeriod(eq(userId), from.capture(), to.capture());
        assertThat(from.getValue()).isEqualTo(LocalDateTime.of(2026, 10, 31, 23, 0));
        // Intervalle semi-ouvert : minuit Paris du mois suivant (23:00 UTC en hiver) est exclu.
        assertThat(to.getValue()).isEqualTo(LocalDateTime.of(2026, 11, 30, 23, 0));
    }

    @Test
    void resetsOn_findDAnnee_janvierSuivant() {
        PublishingEligibilityService decembre = new PublishingEligibilityService(announcements, applications, users,
                weeklyCap(false), Clock.fixed(Instant.parse("2026-12-31T22:00:00Z"), ZoneId.of("UTC")));

        assertThat(decembre.evaluate(user).resetsOn()).isEqualTo(LocalDate.of(2027, 1, 1));
    }

    @Test
    void mois_suitMinuitParis_pasMinuitUtc() {
        // 23:30 UTC le 31/12 = 00:30 le 1er janvier à Paris : le mois compté est déjà janvier.
        PublishingEligibilityService passage = new PublishingEligibilityService(announcements, applications, users,
                weeklyCap(false), Clock.fixed(Instant.parse("2026-12-31T23:30:00Z"), ZoneId.of("UTC")));

        assertThat(passage.evaluate(user).resetsOn()).isEqualTo(LocalDate.of(2027, 2, 1));
        ArgumentCaptor<LocalDateTime> from = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(announcements).countPublishedInPeriod(eq(userId), from.capture(), any());
        assertThat(from.getValue()).isEqualTo(LocalDateTime.of(2026, 12, 31, 23, 0));
    }

    // ── Verrou de la ligne utilisateur (course entre deux publications simultanées) ──

    @Test
    void evaluateForPublishing_limiteApplicable_verrouilleLaLigneAvantDeCompter() {
        user.setMonthlyTripLimit(2);
        used(1);

        PublishingEligibilityResponse r = service.evaluateForPublishing(user, List.of(DAY));

        assertThat(r.reason()).isEqualTo(PublishingEligibilityReason.OK);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(users, announcements);
        order.verify(users).findByIdForUpdate(userId);
        order.verify(announcements).countPublishedInPeriod(eq(userId), any(), any());
    }

    @Test
    void evaluateForPublishing_limiteApplicable_decisionSurLeComptePrisApresLeVerrou() {
        user.setMonthlyTripLimit(1);
        used(1);

        assertThat(service.evaluateForPublishing(user, List.of(DAY)).reason())
                .isEqualTo(PublishingEligibilityReason.STATUS_REQUIRED);
        verify(users).findByIdForUpdate(userId);
    }

    @Test
    void evaluateForPublishing_sansLimite_neVerrouillePas() {
        used(3);

        service.evaluateForPublishing(user, List.of(DAY));

        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).findByIdForUpdate(any());
    }

    @Test
    void evaluateForPublishing_gpProAvecLimiteSaisie_neVerrouillePas() {
        user.setGpPro(true);
        user.setMonthlyTripLimit(1);
        used(5);

        assertThat(service.evaluateForPublishing(user, List.of(DAY)).reason()).isEqualTo(PublishingEligibilityReason.OK);
        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).findByIdForUpdate(any());
    }

    @Test
    void evaluate_pourLEcranOuL_admin_neVerrouillePasMemeAvecUneLimite() {
        user.setMonthlyTripLimit(1);
        used(1);

        service.evaluate(user);

        org.mockito.Mockito.verify(users, org.mockito.Mockito.never()).findByIdForUpdate(any());
    }

    // ── Plusieurs trajets d'un coup (voyage multi-étapes) ──

    @Test
    void evaluateForPublishing_nTrajets_refuseSiLeTotalDepasseLaLimite_avantToutePublication() {
        user.setMonthlyTripLimit(3);
        user.setTravelerStatus(TravelerStatus.INDIVIDUAL);
        used(1);

        assertThat(service.evaluateForPublishing(user, days(2)).reason()).isEqualTo(PublishingEligibilityReason.OK);
        assertThat(service.evaluateForPublishing(user, days(3)).reason())
                .isEqualTo(PublishingEligibilityReason.LIMIT_REACHED);
    }

    @Test
    void evaluateForPublishing_nTrajets_memesMotifsQueLeCasSimple() {
        user.setMonthlyTripLimit(3);
        used(2);
        assertThat(service.evaluateForPublishing(user, days(2)).reason())
                .isEqualTo(PublishingEligibilityReason.STATUS_REQUIRED);
        when(applications.findFirstByUserIdAndStatusIn(eq(userId), any()))
                .thenReturn(Optional.of(new GpProApplicationEntity()));
        assertThat(service.evaluateForPublishing(user, days(2)).reason())
                .isEqualTo(PublishingEligibilityReason.GP_PRO_PENDING);
    }

    @Test
    void evaluateForPublishing_nTrajets_gpProJamaisLimite() {
        user.setGpPro(true);
        user.setMonthlyTripLimit(1);
        used(0);

        assertThat(service.evaluateForPublishing(user, days(5)).reason()).isEqualTo(PublishingEligibilityReason.OK);
    }

    @Test
    void evaluateForPublishing_unSeulTrajet_equivautALaRegleUsedInferieurALimite() {
        user.setMonthlyTripLimit(2);
        used(1);
        assertThat(service.evaluateForPublishing(user, days(1)).reason()).isEqualTo(PublishingEligibilityReason.OK);
        used(2);
        assertThat(service.evaluateForPublishing(user, days(1)).reason())
                .isEqualTo(PublishingEligibilityReason.STATUS_REQUIRED);
    }
}
