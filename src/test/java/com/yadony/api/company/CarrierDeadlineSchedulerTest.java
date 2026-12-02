package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CarrierDeadlineSchedulerTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CarrierNotifications notifications = mock(CarrierNotifications.class);
    private final CompanyMemberRepository members = mock(CompanyMemberRepository.class);
    private final CompanyPolicy policy = new CompanyPolicy(users, org.mockito.Mockito.mock(com.yadony.api.gppro.CompanyProofRepository.class));

    private CarrierDeadlineScheduler scheduler;
    private UserEntity company;

    @BeforeEach
    void setUp() {
        company = new UserEntity();
        ReflectionTestUtils.setField(company, "id", UUID.randomUUID());
        company.setGpPro(true);
        company.setBusinessName("Acme Transit");
        company.setBusinessCountry("FR");
        when(users.findById(company.getId())).thenReturn(Optional.of(company));
        when(members.existsByCompanyIdAndRoleAndStatus(company.getId(), CompanyMemberRole.TRAVELER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(true);
        scheduler = new CarrierDeadlineScheduler(announcements, users, policy, notifications, members,
                CompanyProperties.defaults(true), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private AnnouncementEntity trip(LocalDate date, int stage) {
        AnnouncementEntity a = new AnnouncementEntity();
        ReflectionTestUtils.setField(a, "id", UUID.randomUUID());
        a.setTravelerId(company.getId());
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(date);
        a.setDepartureTime(LocalTime.of(10, 0));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setCarrierReminderStage((short) stage);
        when(announcements.findCompanyTripsWithoutCarrierDepartingBetween(any(), any())).thenReturn(List.of(a));
        return a;
    }

    @Test
    void reminds_company_once_at_72h_without_carrier() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 12, 1), 0); // ~71 h
        when(announcements.advanceCarrierReminderStage(a.getId(), (short) 1)).thenReturn(1);

        scheduler.run(NOW);

        verify(notifications).companyReminder(company.getId(), a);
        verify(notifications, never()).companyFallback(any(), any());
    }

    @Test
    void does_not_remind_before_72h() {
        trip(LocalDate.of(2026, 12, 5), 0);

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
        verify(announcements, never()).advanceCarrierReminderStage(any(), anyShort());
    }

    @Test
    void at_48h_notifies_company_it_is_the_traveler_and_sets_stage_2() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 11, 30), 1); // ~33 h
        when(announcements.advanceCarrierReminderStage(a.getId(), (short) 2)).thenReturn(1);

        scheduler.run(NOW);

        verify(announcements).advanceCarrierReminderStage(a.getId(), (short) 2);
        verify(notifications).companyFallback(company.getId(), a);
        verify(notifications, never()).companyReminder(any(), any());
    }

    @Test
    void run_twice_sends_nothing_new() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 12, 1), 0);
        // Premier passage : le stade est gagné ; second : déjà avancé, la base répond 0 (et la ligne n'est plus listée).
        when(announcements.advanceCarrierReminderStage(a.getId(), (short) 1)).thenReturn(1, 0);

        scheduler.run(NOW);
        a.setCarrierReminderStage((short) 1);
        scheduler.run(NOW.plusSeconds(3600));

        verify(notifications, org.mockito.Mockito.times(1)).companyReminder(company.getId(), a);
    }

    @Test
    void concurrent_run_that_loses_the_stage_race_sends_nothing() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 12, 1), 0);
        when(announcements.advanceCarrierReminderStage(a.getId(), (short) 1)).thenReturn(0);

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
    }

    @Test
    void no_cancellation_no_refund_at_deadline() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 11, 30), 1);
        when(announcements.advanceCarrierReminderStage(a.getId(), (short) 2)).thenReturn(1);

        scheduler.run(NOW);

        verify(announcements).findCompanyTripsWithoutCarrierDepartingBetween(any(), any());
        verify(announcements).advanceCarrierReminderStage(a.getId(), (short) 2);
        org.mockito.Mockito.verifyNoMoreInteractions(announcements);
        org.assertj.core.api.Assertions.assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
    }

    @Test
    void skips_trips_with_carrier() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 11, 30), 0);
        ReflectionTestUtils.setField(a, "carrierId", UUID.randomUUID());

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
        verify(announcements, never()).advanceCarrierReminderStage(any(), anyShort());
    }

    @Test
    void skips_departed_trips() {
        trip(LocalDate.of(2026, 11, 28), 1); // 10 h Paris = 09 h UTC, déjà passé

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
    }

    @Test
    void skips_non_company_creators() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 11, 30), 0);
        company.setGpPro(false);

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
        verify(announcements, never()).advanceCarrierReminderStage(eq(a.getId()), anyShort());
    }

    @Test
    void one_failing_trip_does_not_stop_the_others() {
        AnnouncementEntity a = trip(LocalDate.of(2026, 12, 1), 0);
        AnnouncementEntity b = trip(LocalDate.of(2026, 12, 1), 0);
        when(announcements.findCompanyTripsWithoutCarrierDepartingBetween(any(), any())).thenReturn(List.of(a, b));
        when(announcements.advanceCarrierReminderStage(a.getId(), (short) 1)).thenThrow(new IllegalStateException("x"));
        when(announcements.advanceCarrierReminderStage(b.getId(), (short) 1)).thenReturn(1);

        scheduler.run(NOW);

        verify(notifications).companyReminder(company.getId(), b);
    }

    @Test
    void flag_off_sends_nothing_and_keeps_the_stage() {
        scheduler = new CarrierDeadlineScheduler(announcements, users, policy, notifications, members,
                CompanyProperties.defaults(false), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                Clock.fixed(NOW, ZoneOffset.UTC));
        trip(LocalDate.of(2026, 11, 30), 1);

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
        verify(announcements, never()).advanceCarrierReminderStage(any(), anyShort());
        verify(announcements, never()).findCompanyTripsWithoutCarrierDepartingBetween(any(), any());
    }

    @Test
    void company_without_accepted_member_is_left_alone() {
        when(members.existsByCompanyIdAndRoleAndStatus(company.getId(), CompanyMemberRole.TRAVELER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(false);
        trip(LocalDate.of(2026, 12, 1), 0);

        scheduler.run(NOW);

        verifyNoInteractions(notifications);
        verify(announcements, never()).advanceCarrierReminderStage(any(), anyShort());
    }
}
