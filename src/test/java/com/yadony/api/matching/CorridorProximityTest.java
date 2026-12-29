package com.yadony.api.matching;

import com.yadony.api.matching.CorridorProximity.Gap;
import com.yadony.api.matching.CorridorProximity.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class CorridorProximityTest {

    private static final Map<String, String> COUNTRIES = Map.of(
            "paris", "FR", "lyon", "FR", "marseille", "FR",
            "dakar", "SN", "thiès", "SN", "abidjan", "CI");

    private static Optional<String> lookup(String city) {
        return Optional.ofNullable(COUNTRIES.get(city.toLowerCase()));
    }

    private static Route route(String departure, String arrival) {
        return Route.of(departure, arrival, CorridorProximityTest::lookup);
    }

    @ParameterizedTest(name = "trajet {0} vers {1}, demande {2} vers {3} : {4}")
    @CsvSource(nullValues = "-", value = {
            "Paris, Dakar, Paris, Thiès, ARRIVAL",
            "Paris, Dakar, Lyon, Dakar, DEPARTURE",
            "Paris, Dakar, ' paris , France', Thiès, ARRIVAL",
            "Paris, Dakar, Paris, Dakar, -",
            "Paris, Dakar, Paris, Abidjan, -",
            "Paris, Dakar, Lyon, Thiès, -",
            "Paris, Dakar, Dakar, Paris, -",
            "Paris, Dakar, Paris, Villeinconnue, -",
            // Trajet intérieur : sinon toute la France correspondrait.
            "Paris, Lyon, Paris, Marseille, -",
    })
    void gap_followsTheSameCountryRule(String tripFrom, String tripTo, String from, String to, Gap expected) {
        assertThat(CorridorProximity.gap(route(tripFrom, tripTo), route(from, to)))
                .isEqualTo(Optional.ofNullable(expected));
    }

    @Test
    void gap_tripWithoutCountry_isEmpty() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Dakar");

        assertThat(CorridorProximity.gap(Route.of(trip), route("Paris", "Thiès"))).isEmpty();
    }

    /** Le pays enregistré sur le trajet prime : Paris (Texas) n'est pas le Paris de la demande. */
    @Test
    void gap_usesTheCountryStoredOnTheTrip() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Dakar");
        trip.setDepartureCountryCode("fr");
        trip.setArrivalCountryCode("SN");
        assertThat(CorridorProximity.gap(Route.of(trip), route("Paris", "Thiès"))).contains(Gap.ARRIVAL);

        trip.setDepartureCountryCode("US");
        assertThat(CorridorProximity.gap(Route.of(trip), route("Paris", "Thiès"))).isEmpty();
    }

    @Test
    void cityKey_ignoresCaseSpacesAndWhatFollowsTheComma() {
        assertThat(CorridorProximity.cityKey(" Paris , France")).isEqualTo("paris");
        assertThat(CorridorProximity.cityKey(null)).isEmpty();
    }
}
