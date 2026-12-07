package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.events.ExternalDeliveryQuestionEvent;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Relance de la question de livraison : un événement par trajet (jamais un par colis), chaque colis compté marqué, et
 * la pause de nuit des déclarations respectée à l'heure du lieu d'arrivée.
 */
class ExternalDeliveryQuestionSchedulerTest {

    /** 12 h UTC : midi à Dakar (UTC), hors pause. */
    private static final Instant NOON = Instant.parse("2026-12-06T12:00:00Z");
    /** 23 h UTC : dans la pause de nuit à Dakar (22 h - 7 h). */
    private static final Instant NIGHT = Instant.parse("2026-12-06T23:00:00Z");

    private final UUID creator = UUID.randomUUID();
    private final UUID carrier = UUID.randomUUID();
    private final UUID tripA = UUID.randomUUID();
    private final UUID tripB = UUID.randomUUID();

    private ExternalParcelRepository parcels;
    private TripPort trips;
    private ApplicationEventPublisher publisher;
    private ExternalDeliveryQuestionScheduler scheduler;
    private final Map<UUID, ExternalParcelEntity> store = new HashMap<>();

    @BeforeEach
    void setUp() {
        parcels = mock(ExternalParcelRepository.class);
        trips = mock(TripPort.class);
        publisher = mock(ApplicationEventPublisher.class);
        ExternalParcelsProperties properties = new ExternalParcelsProperties(true, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app", "-", Duration.ofDays(90),
                Duration.ofDays(30), Duration.ofDays(30), Duration.ofDays(30));
        scheduler = new ExternalDeliveryQuestionScheduler(parcels, trips, properties, publisher,
                mock(PlatformTransactionManager.class), "22:00", "07:00");
        when(parcels.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0))));
        for (UUID trip : List.of(tripA, tripB)) {
            when(trips.findForPublicPage(trip)).thenReturn(Optional.of(new TripView(trip, creator, carrier, "ARRIVED",
                    true, false, null, "Paris", trip.equals(tripA) ? "Dakar" : "Abidjan", null, "FR", "SN")));
            when(trips.arrivalZone(trip)).thenReturn(ZoneId.of("Africa/Dakar"));
        }
        // Le porteur voit ces deux trajets dans sa liste « à confirmer » (fenêtre du port des trajets).
        when(trips.announcementIdsCarriedBy(carrier)).thenReturn(List.of(tripA, tripB));
    }

    private ExternalParcelRepository.ParcelToAsk due(UUID trip, Instant at) {
        UUID id = UUID.randomUUID();
        ExternalParcelEntity p = new ExternalParcelEntity(trip, creator, creator, "DON-" + id.toString().substring(0, 8),
                "tok", "hash", "external_parcels/x.jpg", new BigDecimal("2.00"), "Vêtements");
        p.setStatus(ExternalParcelStatus.ARRIVED);
        p.setDeliveryQuestionDueAt(LocalDateTime.ofInstant(at, ZoneOffset.UTC).minusHours(1));
        ReflectionTestUtils.setField(p, "id", id);
        store.put(id, p);
        return new ExternalParcelRepository.ParcelToAsk() {
            @Override public UUID getId() { return id; }
            @Override public UUID getAnnouncementId() { return trip; }
        };
    }

    private void dueNow(Instant at, List<ExternalParcelRepository.ParcelToAsk> rows) {
        when(parcels.findToAsk(LocalDateTime.ofInstant(at, ZoneOffset.UTC),
                PageRequest.of(0, ExternalDeliveryQuestionScheduler.BATCH_SIZE))).thenReturn(rows);
    }

    @Test
    void parcelsAreGroupedByTrip_onePushEventPerTrip_andEveryParcelIsMarked() {
        List<ExternalParcelRepository.ParcelToAsk> rows = List.of(due(tripA, NOON), due(tripB, NOON),
                due(tripA, NOON), due(tripA, NOON));
        dueNow(NOON, rows);

        scheduler.runAt(NOON);

        ArgumentCaptor<ExternalDeliveryQuestionEvent> sent = ArgumentCaptor.forClass(ExternalDeliveryQuestionEvent.class);
        verify(publisher, times(2)).publishEvent(sent.capture());
        assertThat(sent.getAllValues()).satisfiesExactly(
                a -> {
                    assertThat(a.announcementId()).isEqualTo(tripA);
                    assertThat(a.arrivalCity()).isEqualTo("Dakar");
                    assertThat(a.parcelIds()).containsExactlyInAnyOrder(rows.get(0).getId(), rows.get(2).getId(),
                            rows.get(3).getId());
                    assertThat(a.recipientUserIds()).containsExactly(creator, carrier);
                },
                b -> {
                    assertThat(b.announcementId()).isEqualTo(tripB);
                    assertThat(b.parcelIds()).containsExactly(rows.get(1).getId());
                });
        assertThat(store.values()).allSatisfy(p -> assertThat(p.getDeliveryQuestionNotifiedAt())
                .isEqualTo(LocalDateTime.ofInstant(NOON, ZoneOffset.UTC)));
    }

    @Test
    void carrierOutsideTheCarriedTripsWindow_isNotPushed_theCreatorStillIs() {
        // Trajet parti depuis plus de 90 jours : la liste « à confirmer » du porteur ne le lit plus
        // (TripPort#announcementIdsCarriedBy), le push ne lui part donc plus : il n'y aurait rien à répondre.
        when(trips.announcementIdsCarriedBy(carrier)).thenReturn(List.of(tripB));
        dueNow(NOON, List.of(due(tripA, NOON)));

        scheduler.runAt(NOON);

        ArgumentCaptor<ExternalDeliveryQuestionEvent> sent = ArgumentCaptor.forClass(ExternalDeliveryQuestionEvent.class);
        verify(publisher).publishEvent(sent.capture());
        assertThat(sent.getValue().recipientUserIds()).containsExactly(creator);
    }

    @Test
    void creatorWhoCarriesHisOwnTrip_isPushedOnce_withoutReadingTheCarrierWindow() {
        when(trips.findForPublicPage(tripA)).thenReturn(Optional.of(new TripView(tripA, creator, creator, "ARRIVED",
                true, false, null, "Paris", "Dakar", null, "FR", "SN")));
        dueNow(NOON, List.of(due(tripA, NOON)));

        scheduler.runAt(NOON);

        ArgumentCaptor<ExternalDeliveryQuestionEvent> sent = ArgumentCaptor.forClass(ExternalDeliveryQuestionEvent.class);
        verify(publisher).publishEvent(sent.capture());
        assertThat(sent.getValue().recipientUserIds()).containsExactly(creator);
        verify(trips, never()).announcementIdsCarriedBy(creator);
    }

    @Test
    void duringQuietHoursAtArrival_nothingIsMarkedNorPushed() {
        dueNow(NIGHT, List.of(due(tripA, NIGHT), due(tripA, NIGHT)));

        scheduler.runAt(NIGHT);

        verify(publisher, never()).publishEvent(any());
        verify(parcels, never()).findByIdForUpdate(any());
        assertThat(store.values()).allSatisfy(p -> assertThat(p.getDeliveryQuestionNotifiedAt()).isNull());
    }

    @Test
    void quietHoursFollowTheArrivalZone() {
        // 23 h UTC = 18 h à Montréal : hors pause, le push part.
        when(trips.arrivalZone(tripA)).thenReturn(ZoneId.of("America/Toronto"));
        dueNow(NIGHT, List.of(due(tripA, NIGHT)));

        scheduler.runAt(NIGHT);

        verify(publisher).publishEvent(any(ExternalDeliveryQuestionEvent.class));
    }

    @Test
    void parcelsAnsweredMeanwhile_areNotCounted_andNoEventWithoutAnyParcelLeft() {
        ExternalParcelRepository.ParcelToAsk row = due(tripA, NOON);
        store.get(row.getId()).setStatus(ExternalParcelStatus.DELIVERED);
        dueNow(NOON, List.of(row));

        scheduler.runAt(NOON);

        verify(publisher, never()).publishEvent(any());
        assertThat(store.get(row.getId()).getDeliveryQuestionNotifiedAt()).isNull();
    }

    @Test
    void tripGone_parcelsAreMarked_withoutAnyPush() {
        when(trips.findForPublicPage(tripA)).thenReturn(Optional.empty());
        ExternalParcelRepository.ParcelToAsk row = due(tripA, NOON);
        dueNow(NOON, List.of(row));

        scheduler.runAt(NOON);

        verify(publisher, never()).publishEvent(any());
        verify(trips, never()).arrivalZone(tripA);
        assertThat(store.get(row.getId()).getDeliveryQuestionNotifiedAt()).isNotNull();
    }

    @Test
    void aFailingTrip_doesNotStopTheOthers() {
        ExternalParcelRepository.ParcelToAsk broken = due(tripA, NOON);
        ExternalParcelRepository.ParcelToAsk fine = due(tripB, NOON);
        when(parcels.findByIdForUpdate(broken.getId())).thenThrow(new IllegalStateException("verrou"));
        dueNow(NOON, List.of(broken, fine));

        scheduler.runAt(NOON);

        ArgumentCaptor<ExternalDeliveryQuestionEvent> sent = ArgumentCaptor.forClass(ExternalDeliveryQuestionEvent.class);
        verify(publisher).publishEvent(sent.capture());
        assertThat(sent.getValue().announcementId()).isEqualTo(tripB);
    }

    @Test
    void flagOff_readsNothing() {
        ExternalParcelsProperties off = new ExternalParcelsProperties(false, 50, Duration.ofHours(24),
                Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app", "-", Duration.ofDays(90),
                Duration.ofDays(30), Duration.ofDays(30), Duration.ofDays(30));
        new ExternalDeliveryQuestionScheduler(parcels, trips, off, publisher, mock(PlatformTransactionManager.class),
                "22:00", "07:00").runAt(NOON);

        verify(parcels, never()).findToAsk(any(), any());
    }
}
