package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.matching.port.ExternalParcelCounts.Counts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Compteurs du trajet : drapeau testé avant toute lecture, équipe décidée par le port du trajet. */
@DisplayName("Compteurs des colis hors Yadony d'un trajet")
class ExternalParcelCountsAdapterTest {

    private final UUID tripId = UUID.randomUUID();
    private final UUID viewerId = UUID.randomUUID();
    private final ExternalParcelRepository parcels = mock(ExternalParcelRepository.class);
    private final TripPort trips = mock(TripPort.class);

    private ExternalParcelCountsAdapter adapter(boolean enabled) {
        return new ExternalParcelCountsAdapter(parcels, new ExternalParcelsProperties(enabled, 50,
                Duration.ofHours(24), Duration.ofDays(365), "https://yadony.com", "https://yadony.com/app",
                "0 0/15 * * * *", Duration.ofDays(90), Duration.ofDays(30),
                Duration.ofDays(30)), trips);
    }

    @Test
    @DisplayName("drapeau éteint : vide, aucune lecture (ni droits ni colis)")
    void flagOff_isEmptyAndReadsNothing() {
        assertThat(adapter(false).forTripTeam(tripId, viewerId)).isEmpty();

        verifyNoInteractions(trips, parcels);
    }

    @Test
    @DisplayName("lecteur nul : vide, aucune lecture")
    void nullViewer_isEmptyAndReadsNothing() {
        assertThat(adapter(true).forTripTeam(tripId, null)).isEmpty();

        verifyNoInteractions(trips, parcels);
    }

    @Test
    @DisplayName("hors équipe : vide, les colis ne sont pas lus")
    void notTeam_isEmptyAndReadsNoParcel() {
        when(trips.isTeamMember(tripId, viewerId)).thenReturn(false);

        assertThat(adapter(true).forTripTeam(tripId, viewerId)).isEmpty();

        verifyNoInteractions(parcels);
    }

    @Test
    @DisplayName("équipe : nombre et somme des kilos des colis comptés")
    void team_sumsCountedParcels() {
        when(trips.isTeamMember(tripId, viewerId)).thenReturn(true);
        when(parcels.findWeightsByAnnouncementIdAndStatusNotIn(any(), any()))
                .thenReturn(List.of(new BigDecimal("2.50"), new BigDecimal("1.25")));

        Optional<Counts> counts = adapter(true).forTripTeam(tripId, viewerId);

        assertThat(counts).hasValueSatisfying(c -> {
            assertThat(c.count()).isEqualTo(2);
            assertThat(c.kg()).isEqualByComparingTo("3.75");
        });
        verify(parcels).findWeightsByAnnouncementIdAndStatusNotIn(tripId,
                List.of(ExternalParcelStatus.CANCELLED, ExternalParcelStatus.RETURNED));
    }

    @Test
    @DisplayName("équipe sans colis : zéro colis, zéro kilo")
    void team_withoutParcel_isZero() {
        when(trips.isTeamMember(tripId, viewerId)).thenReturn(true);
        when(parcels.findWeightsByAnnouncementIdAndStatusNotIn(any(), any())).thenReturn(List.of());

        assertThat(adapter(true).forTripTeam(tripId, viewerId)).hasValueSatisfying(c -> {
            assertThat(c.count()).isZero();
            assertThat(c.kg()).isEqualByComparingTo("0");
        });
    }

    @Test
    @DisplayName("arrivée, drapeau éteint : aucun colis vu, aucune lecture")
    void arrivalFacts_flagOff_isNoneAndReadsNothing() {
        assertThat(adapter(false).arrivalFacts(tripId))
                .isEqualTo(com.yadony.api.matching.port.ExternalParcelCounts.ArrivalFacts.NONE);

        verifyNoInteractions(trips, parcels);
    }

    @Test
    @DisplayName("arrivée : un colis chez le voyageur est vivant et en route")
    void arrivalFacts_withTraveler_isLiveAndDeparted() {
        when(parcels.existsByAnnouncementIdAndStatusIn(tripId, List.of(ExternalParcelStatus.WITH_TRAVELER)))
                .thenReturn(true);

        var facts = adapter(true).arrivalFacts(tripId);

        assertThat(facts.live()).isTrue();
        assertThat(facts.withTraveler()).isTrue();
    }

    @Test
    @DisplayName("arrivée : un colis encore au magasin de départ est vivant mais pas en route")
    void arrivalFacts_atDepartureStoreOnly_isLiveNotDeparted() {
        when(parcels.existsByAnnouncementIdAndStatusIn(tripId, List.of(ExternalParcelStatus.AT_DEPARTURE_STORE)))
                .thenReturn(true);

        var facts = adapter(true).arrivalFacts(tripId);

        assertThat(facts.live()).isTrue();
        assertThat(facts.withTraveler()).isFalse();
    }

    @Test
    @DisplayName("annulation ou suppression du trajet : colis au magasin, chez le voyageur ou arrivés, même drapeau éteint")
    void blocksTripRemoval_readsLiveStatusesWhateverTheFlag() {
        when(parcels.existsByAnnouncementIdAndStatusIn(tripId, List.of(ExternalParcelStatus.AT_DEPARTURE_STORE,
                ExternalParcelStatus.WITH_TRAVELER, ExternalParcelStatus.ARRIVED))).thenReturn(true);

        assertThat(adapter(false).blocksTripRemoval(tripId)).isTrue();
        assertThat(adapter(true).blocksTripRemoval(UUID.randomUUID())).isFalse();
    }
}
