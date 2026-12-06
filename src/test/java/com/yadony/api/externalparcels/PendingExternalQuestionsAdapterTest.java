package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.declaration.PendingExternalQuestions.Question;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Lecture inversée des questions dues : d'abord les trajets qui ont une question due, puis ceux du compte parmi eux,
 * puis les colis. Jamais la liste de tous les trajets du compte.
 */
class PendingExternalQuestionsAdapterTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 6, 12, 0);

    private static final org.springframework.data.domain.PageRequest CANDIDATES =
            org.springframework.data.domain.PageRequest.of(0, PendingExternalQuestionsAdapter.MAX_CANDIDATE_TRIPS);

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

    @Test
    void noQuestionDueAnywhere_isEmpty_andNeverAsksTheTripPort() {
        when(parcels.findAnnouncementIdsWithQuestionDue(NOW, CANDIDATES)).thenReturn(List.of());

        assertThat(adapter.pendingFor(userId, NOW)).isEmpty();

        verifyNoInteractions(trips);
    }

    @Test
    void dueQuestionsOnTripsOfOthers_areNotListed() {
        when(parcels.findAnnouncementIdsWithQuestionDue(NOW, CANDIDATES)).thenReturn(List.of(otherTripId));
        when(trips.announcementIdsOfCreatorOrCarrier(userId, List.of(otherTripId))).thenReturn(List.of());

        assertThat(adapter.pendingFor(userId, NOW)).isEmpty();

        verify(parcels, never()).findQuestionsDue(any(), any(), any(Pageable.class));
    }

    @Test
    void dueQuestions_areNarrowedToTheCallersTrips_thenRead() {
        when(parcels.findAnnouncementIdsWithQuestionDue(NOW, CANDIDATES)).thenReturn(List.of(tripId, otherTripId));
        when(trips.announcementIdsOfCreatorOrCarrier(userId, List.of(tripId, otherTripId))).thenReturn(List.of(tripId));
        ExternalParcelEntity parcel = new ExternalParcelEntity(tripId, userId, "DON-AAAA1111", "tok", "hash",
                "external_parcels/x.jpg", new BigDecimal("2.00"), "Vêtements");
        parcel.setSender("Awa Diallo", "+33612345678", "k1");
        parcel.setRecipient("Moussa Traore", "+221771234567", "k2");
        parcel.setDeliveryQuestionDueAt(NOW.minusHours(1));
        UUID id = UUID.randomUUID();
        ReflectionTestUtils.setField(parcel, "id", id);
        when(parcels.findQuestionsDue(List.of(tripId), NOW, org.springframework.data.domain.PageRequest.of(0,
                PendingExternalQuestionsAdapter.MAX_QUESTIONS))).thenReturn(List.of(parcel));

        List<Question> questions = adapter.pendingFor(userId, NOW);

        assertThat(questions).singleElement().satisfies(q -> {
            assertThat(q.parcelId()).isEqualTo(id);
            assertThat(q.announcementId()).isEqualTo(tripId);
            assertThat(q.trackingNumber()).isEqualTo("DON-AAAA1111");
            assertThat(q.senderName()).isEqualTo("Awa Diallo");
            assertThat(q.recipientName()).isEqualTo("Moussa Traore");
            assertThat(q.dueAt()).isEqualTo(NOW.minusHours(1));
        });
    }
}
