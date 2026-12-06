package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.declaration.PendingExternalQuestions.Question;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Lecture inversée des questions dues : les trajets qui ont une question due, par pages avec pagination par clé et
 * réduits page à page à ceux du compte, puis les colis. Jamais la liste de tous les trajets du compte, jamais de
 * plafond global avant le filtre par compte.
 */
class PendingExternalQuestionsAdapterTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 6, 12, 0);

    private static final PageRequest PAGE = PageRequest.of(0, PendingExternalQuestionsAdapter.PAGE_SIZE);
    private static final PageRequest QUESTIONS = PageRequest.of(0, PendingExternalQuestionsAdapter.MAX_QUESTIONS);

    private final UUID userId = UUID.randomUUID();
    private final UUID tripId = UUID.randomUUID();
    private final UUID otherTripId = UUID.randomUUID();

    private ExternalParcelRepository parcels;
    private TripPort trips;
    private PendingExternalQuestionsAdapter adapter;

    @BeforeEach
    void setUp() {
        parcels = mock(ExternalParcelRepository.class);
        trips = mock(TripPort.class);
        adapter = adapter(true);
    }

    private PendingExternalQuestionsAdapter adapter(boolean enabled) {
        ExternalParcelsProperties properties = new ExternalParcelsProperties(enabled, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app", "-", Duration.ofDays(90),
                Duration.ofDays(30),
                Duration.ofDays(30));
        return new PendingExternalQuestionsAdapter(parcels, trips, properties);
    }

    @Test
    void enabled_followsTheFlag() {
        assertThat(adapter(true).enabled()).isTrue();
        assertThat(adapter(false).enabled()).isFalse();
    }

    @Test
    void flagOff_isEmptyWithoutAnyRead() {
        assertThat(adapter(false).pendingFor(userId, NOW)).isEmpty();

        verifyNoInteractions(parcels, trips);
    }

    private static ExternalParcelRepository.QuestionDueTrip due(UUID announcementId, LocalDateTime minDue) {
        return new ExternalParcelRepository.QuestionDueTrip() {
            @Override public UUID getAnnouncementId() { return announcementId; }
            @Override public LocalDateTime getMinDue() { return minDue; }
        };
    }

    /** Une page pleine de trajets d'autres comptes, échus avant {@code base}. */
    private static List<ExternalParcelRepository.QuestionDueTrip> fullPageOfOthers(LocalDateTime base) {
        return IntStream.range(0, PendingExternalQuestionsAdapter.PAGE_SIZE)
                .mapToObj(i -> due(UUID.randomUUID(), base.minusMinutes(PendingExternalQuestionsAdapter.PAGE_SIZE - i)))
                .toList();
    }

    private ExternalParcelEntity dueParcel(UUID announcementId) {
        ExternalParcelEntity parcel = new ExternalParcelEntity(announcementId, userId, "DON-AAAA1111", "tok", "hash",
                "external_parcels/x.jpg", new BigDecimal("2.00"), "Vêtements");
        parcel.setSender("Awa Diallo", "+33612345678", "k1");
        parcel.setRecipient("Moussa Traore", "+221771234567", "k2");
        parcel.setDeliveryQuestionDueAt(NOW.minusHours(1));
        ReflectionTestUtils.setField(parcel, "id", UUID.randomUUID());
        return parcel;
    }

    @Test
    void noQuestionDueAnywhere_isEmpty_andNeverAsksTheTripPort() {
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(List.of());

        assertThat(adapter.pendingFor(userId, NOW)).isEmpty();

        verifyNoInteractions(trips);
        verify(parcels, never()).findQuestionsDue(any(), any(), any(Pageable.class));
    }

    @Test
    void dueQuestionsOnTripsOfOthers_areNotListed() {
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(List.of(due(otherTripId, NOW.minusHours(2))));
        when(trips.announcementIdsOfCreatorOrCarrier(userId, List.of(otherTripId))).thenReturn(List.of());

        assertThat(adapter.pendingFor(userId, NOW)).isEmpty();

        verify(parcels, never()).findQuestionsDue(any(), any(), any(Pageable.class));
        verify(parcels, never()).findTripsWithQuestionDueAfter(any(), any(), any(), any());
    }

    @Test
    void dueQuestions_areNarrowedToTheCallersTrips_thenRead() {
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(List.of(
                due(tripId, NOW.minusHours(3)), due(otherTripId, NOW.minusHours(2))));
        when(trips.announcementIdsOfCreatorOrCarrier(userId, List.of(tripId, otherTripId))).thenReturn(List.of(tripId));
        ExternalParcelEntity parcel = dueParcel(tripId);
        when(parcels.findQuestionsDue(Set.of(tripId), NOW, QUESTIONS)).thenReturn(List.of(parcel));

        List<Question> questions = adapter.pendingFor(userId, NOW);

        assertThat(questions).singleElement().satisfies(q -> {
            assertThat(q.parcelId()).isEqualTo(parcel.getId());
            assertThat(q.announcementId()).isEqualTo(tripId);
            assertThat(q.trackingNumber()).isEqualTo("DON-AAAA1111");
            assertThat(q.senderName()).isEqualTo("Awa Diallo");
            assertThat(q.recipientName()).isEqualTo("Moussa Traore");
            assertThat(q.dueAt()).isEqualTo(NOW.minusHours(1));
        });
    }

    @Test
    void callersTripBeyondTheFirstPage_isStillFound_byKeysetPaging() {
        List<ExternalParcelRepository.QuestionDueTrip> first = fullPageOfOthers(NOW.minusDays(300));
        ExternalParcelRepository.QuestionDueTrip last = first.get(first.size() - 1);
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(first);
        when(parcels.findTripsWithQuestionDueAfter(NOW, last.getMinDue(), last.getAnnouncementId(), PAGE))
                .thenReturn(List.of(due(tripId, NOW.minusHours(1))));
        when(trips.announcementIdsOfCreatorOrCarrier(eq(userId), anyCollection())).thenAnswer(inv -> {
            java.util.Collection<UUID> candidates = inv.getArgument(1);
            return candidates.contains(tripId) ? List.of(tripId) : List.of();
        });
        ExternalParcelEntity parcel = dueParcel(tripId);
        when(parcels.findQuestionsDue(Set.of(tripId), NOW, QUESTIONS)).thenReturn(List.of(parcel));

        assertThat(adapter.pendingFor(userId, NOW)).singleElement()
                .satisfies(q -> assertThat(q.announcementId()).isEqualTo(tripId));
        verify(trips, times(2)).announcementIdsOfCreatorOrCarrier(eq(userId), anyCollection());
    }

    @Test
    void readingStops_whenTheCallerHasEnoughTrips() {
        List<ExternalParcelRepository.QuestionDueTrip> first = fullPageOfOthers(NOW.minusDays(10));
        List<UUID> mine = first.stream().limit(PendingExternalQuestionsAdapter.MAX_QUESTIONS)
                .map(ExternalParcelRepository.QuestionDueTrip::getAnnouncementId).toList();
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(first);
        when(trips.announcementIdsOfCreatorOrCarrier(eq(userId), anyCollection())).thenReturn(mine);
        when(parcels.findQuestionsDue(new LinkedHashSet<>(mine), NOW, QUESTIONS)).thenReturn(List.of());

        assertThat(adapter.pendingFor(userId, NOW)).isEmpty();

        verify(parcels, never()).findTripsWithQuestionDueAfter(any(), any(), any(), any());
    }

    @Test
    void manyPagesScanned_logsAWarning() {
        int pageCount = PendingExternalQuestionsAdapter.WARN_AFTER_PAGES + 1;
        List<List<ExternalParcelRepository.QuestionDueTrip>> pages = new ArrayList<>();
        for (int i = 0; i < pageCount; i++) {
            pages.add(fullPageOfOthers(NOW.minusDays(300 - i)));
        }
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(pages.get(0));
        for (int i = 0; i < pageCount - 1; i++) {
            ExternalParcelRepository.QuestionDueTrip last = pages.get(i).get(PendingExternalQuestionsAdapter.PAGE_SIZE - 1);
            when(parcels.findTripsWithQuestionDueAfter(NOW, last.getMinDue(), last.getAnnouncementId(), PAGE))
                    .thenReturn(pages.get(i + 1));
        }
        when(trips.announcementIdsOfCreatorOrCarrier(eq(userId), anyCollection())).thenReturn(List.of());
        Logger logger = (Logger) LoggerFactory.getLogger(PendingExternalQuestionsAdapter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(adapter.pendingFor(userId, NOW)).isEmpty();
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains(pageCount + " pages");
        });
        verify(trips, times(pageCount)).announcementIdsOfCreatorOrCarrier(eq(userId), anyCollection());
    }

    @Test
    void fewPagesScanned_logsNoWarning() {
        when(parcels.findTripsWithQuestionDue(NOW, PAGE)).thenReturn(List.of(due(otherTripId, NOW.minusHours(2))));
        when(trips.announcementIdsOfCreatorOrCarrier(eq(userId), anyCollection())).thenReturn(List.of());
        Logger logger = (Logger) LoggerFactory.getLogger(PendingExternalQuestionsAdapter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            adapter.pendingFor(userId, NOW);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).noneMatch(e -> e.getLevel() == Level.WARN);
    }
}
