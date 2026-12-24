package com.yadony.api.shopping;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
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
    private final ShoppingReplyReminderService replies = mock(ShoppingReplyReminderService.class);
    private final ShoppingScheduler scheduler = new ShoppingScheduler(parcels, reminders, expiry, replies);
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final LocalDateTime now = LocalDateTime.of(2026, 12, 12, 10, 0);

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger schedulerLogger = (Logger) LoggerFactory.getLogger(ShoppingScheduler.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        schedulerLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        schedulerLogger.detachAppender(logs);
    }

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
    void aFailingExpiryDoesNotStopTheNextOnes_andTheScanUsesTheServiceCutoff() {
        LocalDateTime cutoff = LocalDateTime.of(2026, 10, 13, 10, 0);
        when(expiry.cutoff(now)).thenReturn(cutoff);
        when(parcels.findExpiredDeferralBidIds(eq(cutoff), any(Pageable.class))).thenReturn(List.of(first, second));
        when(expiry.expireIfDue(first, now)).thenThrow(new IllegalStateException("base indisponible"));
        when(expiry.expireIfDue(second, now)).thenReturn(true);

        scheduler.cancelExpiredDeferralsAt(now);

        verify(expiry).expireIfDue(second, now);
    }

    /**
     * Une violation de contrainte de PostgreSQL cite la ligne entière (« Failing row contains (…) », rue et nom compris) :
     * ni le message ni la trace ne sont journalisés, seulement l'identifiant du colis et le type d'erreur.
     */
    @Test
    void aFailedExpiryIsLoggedWithTheBidIdAndTheErrorTypeOnly() {
        when(expiry.cutoff(now)).thenReturn(now);
        when(parcels.findExpiredDeferralBidIds(eq(now), any(Pageable.class))).thenReturn(List.of(first));
        when(expiry.expireIfDue(first, now)).thenThrow(new IllegalStateException(SENSITIVE));

        scheduler.cancelExpiredDeferralsAt(now);

        assertLoggedWithoutPersonalData(first);
    }

    @Test
    void aFailedReminderIsLoggedWithTheBidIdAndTheErrorTypeOnly() {
        when(parcels.findReminderCandidates(any(LocalDate.class), any(LocalDate.class), any(Pageable.class)))
                .thenReturn(List.of(first));
        when(reminders.remindIfDue(first, now)).thenThrow(new IllegalStateException(SENSITIVE));

        scheduler.sendRemindersAt(now);

        assertLoggedWithoutPersonalData(first);
    }

    @Test
    void aFailingReplyReminderDoesNotStopTheNextOnes_andIsLoggedWithoutPersonalData() {
        LocalDateTime cutoff = now.minusHours(24);
        when(replies.cutoff(now)).thenReturn(cutoff);
        when(parcels.findReplyOverdueCandidates(eq(cutoff), any(Pageable.class))).thenReturn(List.of(first, second));
        when(replies.remindIfDue(first, now)).thenThrow(new IllegalStateException(SENSITIVE));
        when(replies.remindIfDue(second, now)).thenReturn(true);

        scheduler.remindOverdueRepliesAt(now);

        verify(replies).remindIfDue(second, now);
        assertLoggedWithoutPersonalData(first);
    }

    static final String SENSITIVE = "Failing row contains (12 rue des Lilas, Fatou Sylla)";

    private void assertLoggedWithoutPersonalData(UUID bidId) {
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains(bidId.toString()).contains("IllegalStateException")
                    .doesNotContain("Lilas").doesNotContain("Sylla");
            assertThat(event.getThrowableProxy()).as("aucune trace : son message cite la ligne").isNull();
        });
    }

    @Test
    void theScheduledEntryPointsRunAtTheCurrentTime() {
        when(parcels.findReminderCandidates(any(LocalDate.class), any(LocalDate.class), any(Pageable.class)))
                .thenReturn(List.of());
        when(expiry.cutoff(any(LocalDateTime.class))).thenReturn(now);
        when(parcels.findExpiredDeferralBidIds(any(LocalDateTime.class), any(Pageable.class))).thenReturn(List.of());

        when(replies.cutoff(any(LocalDateTime.class))).thenReturn(now);
        when(parcels.findReplyOverdueCandidates(any(LocalDateTime.class), any(Pageable.class))).thenReturn(List.of());

        scheduler.sendReminders();
        scheduler.cancelExpiredDeferrals();
        scheduler.remindOverdueReplies();

        verify(parcels).findReminderCandidates(any(LocalDate.class), any(LocalDate.class), any(Pageable.class));
        verify(parcels).findExpiredDeferralBidIds(any(LocalDateTime.class), any(Pageable.class));
        verify(parcels).findReplyOverdueCandidates(any(LocalDateTime.class), any(Pageable.class));
    }
}
