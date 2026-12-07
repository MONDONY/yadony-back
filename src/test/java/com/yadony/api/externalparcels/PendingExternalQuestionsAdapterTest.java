package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.declaration.PendingExternalQuestions.Question;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Questions dues du lecteur : ses colis comme créateur du trajet (copie {@code trip_creator_id}) et ceux des trajets
 * qu'il porte, fusionnés, triés, plafonnés. Jamais de lecture de l'arriéré des autres comptes : au plus deux requêtes
 * de colis, quelle que soit la taille de l'arriéré global.
 */
class PendingExternalQuestionsAdapterTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 6, 12, 0);
    private static final PageRequest QUESTIONS = PageRequest.of(0, PendingExternalQuestionsAdapter.MAX_QUESTIONS);

    private final UUID userId = UUID.randomUUID();
    private final UUID ownTrip = UUID.randomUUID();
    private final UUID carriedTrip = UUID.randomUUID();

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
                Duration.ofDays(30), Duration.ofDays(30));
        return new PendingExternalQuestionsAdapter(parcels, trips, properties);
    }

    private ExternalParcelEntity dueParcel(UUID announcementId, LocalDateTime dueAt) {
        ExternalParcelEntity parcel = new ExternalParcelEntity(announcementId, userId, userId, "DON-AAAA1111", "tok",
                "hash", "external_parcels/x.jpg", new BigDecimal("2.00"), "Vêtements");
        parcel.setSender("Awa Diallo", "+33612345678", "k1");
        parcel.setRecipient("Moussa Traore", "+221771234567", "k2");
        parcel.setDeliveryQuestionDueAt(dueAt);
        ReflectionTestUtils.setField(parcel, "id", UUID.randomUUID());
        return parcel;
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
    void creatorQuestions_areReadDirectly_withoutAnyGlobalRead() {
        ExternalParcelEntity parcel = dueParcel(ownTrip, NOW.minusHours(1));
        when(parcels.findQuestionsDueForTripCreator(userId, NOW, QUESTIONS)).thenReturn(List.of(parcel));
        when(trips.announcementIdsCarriedBy(userId)).thenReturn(List.of());

        List<Question> questions = adapter.pendingFor(userId, NOW);

        assertThat(questions).singleElement().satisfies(q -> {
            assertThat(q.parcelId()).isEqualTo(parcel.getId());
            assertThat(q.announcementId()).isEqualTo(ownTrip);
            assertThat(q.trackingNumber()).isEqualTo("DON-AAAA1111");
            assertThat(q.senderName()).isEqualTo("Awa Diallo");
            assertThat(q.recipientName()).isEqualTo("Moussa Traore");
            assertThat(q.dueAt()).isEqualTo(NOW.minusHours(1));
        });
        // Une requête de colis pour le compte, rien d'autre : l'arriéré des autres comptes n'est jamais lu.
        verify(parcels).findQuestionsDueForTripCreator(userId, NOW, QUESTIONS);
        verifyNoMoreInteractions(parcels);
    }

    @Test
    void carrierQuestions_comeFromTheTripsHeCarries() {
        ExternalParcelEntity parcel = dueParcel(carriedTrip, NOW.minusHours(2));
        when(parcels.findQuestionsDueForTripCreator(userId, NOW, QUESTIONS)).thenReturn(List.of());
        when(trips.announcementIdsCarriedBy(userId)).thenReturn(List.of(carriedTrip));
        when(parcels.findQuestionsDue(List.of(carriedTrip), NOW, QUESTIONS)).thenReturn(List.of(parcel));

        assertThat(adapter.pendingFor(userId, NOW)).singleElement()
                .satisfies(q -> assertThat(q.announcementId()).isEqualTo(carriedTrip));
    }

    @Test
    void noCarriedTrip_noCarrierRead() {
        when(parcels.findQuestionsDueForTripCreator(userId, NOW, QUESTIONS)).thenReturn(List.of());
        when(trips.announcementIdsCarriedBy(userId)).thenReturn(List.of());

        assertThat(adapter.pendingFor(userId, NOW)).isEmpty();

        verify(parcels, never()).findQuestionsDue(any(), any(), any(Pageable.class));
    }

    @Test
    void bothSides_areMerged_withoutDuplicate_oldestFirst() {
        ExternalParcelEntity ownOld = dueParcel(ownTrip, NOW.minusHours(10));
        ExternalParcelEntity carriedMiddle = dueParcel(carriedTrip, NOW.minusHours(5));
        ExternalParcelEntity ownRecent = dueParcel(ownTrip, NOW.minusHours(1));
        when(parcels.findQuestionsDueForTripCreator(userId, NOW, QUESTIONS)).thenReturn(List.of(ownOld, ownRecent));
        // Le compte porte aussi son propre trajet : ses colis reviennent des deux côtés, comptés une fois.
        when(trips.announcementIdsCarriedBy(userId)).thenReturn(List.of(ownTrip, carriedTrip));
        when(parcels.findQuestionsDue(List.of(ownTrip, carriedTrip), NOW, QUESTIONS))
                .thenReturn(List.of(ownOld, carriedMiddle, ownRecent));

        assertThat(adapter.pendingFor(userId, NOW)).extracting(Question::parcelId)
                .containsExactly(ownOld.getId(), carriedMiddle.getId(), ownRecent.getId());
    }

    @Test
    void theMergedList_isCappedAtMaxQuestions_keepingTheOldest() {
        int max = PendingExternalQuestionsAdapter.MAX_QUESTIONS;
        List<ExternalParcelEntity> own = IntStream.range(0, max)
                .mapToObj(i -> dueParcel(ownTrip, NOW.minusHours(2L * i + 1))).toList();
        List<ExternalParcelEntity> carried = IntStream.range(0, max)
                .mapToObj(i -> dueParcel(carriedTrip, NOW.minusHours(2L * i + 2))).toList();
        when(parcels.findQuestionsDueForTripCreator(userId, NOW, QUESTIONS)).thenReturn(own);
        when(trips.announcementIdsCarriedBy(userId)).thenReturn(List.of(carriedTrip));
        when(parcels.findQuestionsDue(List.of(carriedTrip), NOW, QUESTIONS)).thenReturn(carried);

        List<Question> questions = adapter.pendingFor(userId, NOW);

        assertThat(questions).hasSize(max);
        assertThat(questions).extracting(Question::dueAt).isSortedAccordingTo(LocalDateTime::compareTo);
        assertThat(questions.get(0).dueAt()).isEqualTo(NOW.minusHours(2L * max));
    }
}
