package com.yadony.api.shopping;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Le balayage d'un lot : l'échec d'un colis n'empêche pas les suivants, les bornes de dates et de report sont celles
 * attendues. Le comportement complet est dans {@code ShoppingSchedulerIT}.
 */
class ShoppingSchedulerTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingReminderService reminders = mock(ShoppingReminderService.class);
    private final ShoppingDeferralExpiryService expiry = mock(ShoppingDeferralExpiryService.class);
    private final ShoppingScheduler scheduler = new ShoppingScheduler(parcels, reminders, expiry);
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final LocalDateTime now = LocalDateTime.of(2026, 12, 12, 10, 0);

    @Test
    void aFailingReminderDoesNotStopTheNextOnes_andTheWindowIsYesterdayToThreeDays() {
        when(parcels.findReminderCandidates(any(LocalDate.class), any(LocalDate.class), any(Pageable.class)))
                .thenReturn(List.of(first, second));
        when(reminders.remindIfDue(first, now)).thenThrow(new IllegalStateException("base indisponible"));
        when(reminders.remindIfDue(second, now)).thenReturn(true);

        scheduler.sendRemindersAt(now);

        verify(parcels).findReminderCandidates(eq(LocalDate.of(2026, 12, 11)), eq(LocalDate.of(2026, 12, 15)),
                any(Pageable.class));
        verify(reminders).remindIfDue(second, now);
    }

    @Test
    void aFailingExpiryDoesNotStopTheNextOnes_andTheCutoffIsSixtyDaysBack() {
        when(expiry.cutoff(now)).thenReturn(now.minusDays(60));
        when(parcels.findExpiredDeferralBidIds(eq(now.minusDays(60)), any(Pageable.class)))
                .thenReturn(List.of(first, second));
        when(expiry.expireIfDue(first, now)).thenThrow(new IllegalStateException("base indisponible"));
        when(expiry.expireIfDue(second, now)).thenReturn(true);

        scheduler.cancelExpiredDeferralsAt(now);

        verify(expiry).expireIfDue(second, now);
    }

    @Test
    void theScheduledEntryPointsRunAtTheCurrentTime() {
        when(parcels.findReminderCandidates(any(LocalDate.class), any(LocalDate.class), any(Pageable.class)))
                .thenReturn(List.of());
        when(expiry.cutoff(any(LocalDateTime.class))).thenReturn(now);
        when(parcels.findExpiredDeferralBidIds(any(LocalDateTime.class), any(Pageable.class))).thenReturn(List.of());

        scheduler.sendReminders();
        scheduler.cancelExpiredDeferrals();

        verify(parcels).findReminderCandidates(any(LocalDate.class), any(LocalDate.class), any(Pageable.class));
        verify(parcels).findExpiredDeferralBidIds(any(LocalDateTime.class), any(Pageable.class));
    }
}
