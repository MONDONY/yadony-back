package com.yadony.api.matching;

import com.yadony.api.matching.CorridorProximity.Route;
import com.yadony.api.requests.entity.PackageRequestEntity;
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
        PackageRequestEntity request = new PackageRequestEntity();
        request.setDepartureCity(departure);
        request.setArrivalCity(arrival);
        return Route.of(request, CorridorProximityTest::lookup);
    }

    @ParameterizedTest(name = "trajet {0} vers {1}, demande {2} vers {3} : {4}")
    @CsvSource({
            "Paris, Dakar, Paris, Thiès, true",
            "Paris, Dakar, Lyon, Dakar, true",
            "Paris, Dakar, ' paris , France', Thiès, true",
            "Paris, Dakar, Paris, Dakar, false",
            "Paris, Dakar, Paris, Abidjan, false",
            "Paris, Dakar, Lyon, Thiès, false",
            "Paris, Dakar, Dakar, Paris, false",
            "Paris, Dakar, Paris, Villeinconnue, false",
            // Trajet intérieur : sinon toute la France correspondrait.
            "Paris, Lyon, Paris, Marseille, false",
    })
    void isNearby_followsTheSameCountryRule(String tripFrom, String tripTo, String from, String to,
                                           boolean expected) {
        assertThat(CorridorProximity.isNearby(route(tripFrom, tripTo), route(from, to))).isEqualTo(expected);
    }

    @Test
    void isNearby_tripWithoutCountry_isEmpty() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Dakar");

        assertThat(CorridorProximity.isNearby(Route.of(trip), route("Paris", "Thiès"))).isFalse();
    }

    /** Le pays enregistré sur le trajet prime : Paris (Texas) n'est pas le Paris de la demande. */
    @Test
    void isNearby_usesTheCountryStoredOnTheTrip() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Dakar");
        trip.setDepartureCountryCode("fr");
        trip.setArrivalCountryCode("SN");
        assertThat(CorridorProximity.isNearby(Route.of(trip), route("Paris", "Thiès"))).isTrue();

        trip.setDepartureCountryCode("US");
        assertThat(CorridorProximity.isNearby(Route.of(trip), route("Paris", "Thiès"))).isFalse();
    }

    /** Saint-Denis : le référentiel rend La Réunion, la plus peuplée ; le pays choisi par l'expéditeur prime. */
    @Test
    void isNearby_usesTheCountryChosenBySender() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setDepartureCity("Paris");
        trip.setArrivalCity("Dakar");
        trip.setDepartureCountryCode("FR");
        trip.setArrivalCountryCode("SN");
        PackageRequestEntity request = new PackageRequestEntity();
        request.setDepartureCity("Saint-Denis");
        request.setArrivalCity("Dakar");
        java.util.function.Function<String, Optional<String>> homonym =
                city -> "Saint-Denis".equals(city) ? Optional.of("RE") : lookup(city);
        assertThat(CorridorProximity.isNearby(Route.of(trip), Route.of(request, homonym))).isFalse();

        request.setDepartureCountryCode("FR");
        assertThat(CorridorProximity.isNearby(Route.of(trip), Route.of(request, homonym))).isTrue();
    }

    @Test
    void cityKey_ignoresCaseSpacesAndWhatFollowsTheComma() {
        assertThat(CorridorProximity.cityKey(" Paris , France")).isEqualTo("paris");
        assertThat(CorridorProximity.cityKey(null)).isEmpty();
    }
}
