package com.yadony.api.matching;

import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Un trajet est « proche » d'une demande quand une seule de ses deux villes est la même et que
 * l'autre est dans le même pays : Paris → Dakar pour une demande Paris → Thiès ou Lyon → Dakar.
 *
 * <p>Règle unique, partagée par la notification du voyageur ({@link MatchingService}) et par la
 * validation de son offre ({@code NegotiationService}) : prévenir d'un colis que le serveur
 * refuserait ensuite mènerait à une impasse.
 */
public final class CorridorProximity {

    /** La ville qui diffère entre le trajet et la demande. */
    public enum Gap { DEPARTURE, ARRIVAL }

    /** Deux villes et leurs pays ISO-2 (nuls quand ils sont inconnus). */
    public record Route(String departureCity, String arrivalCity, String departureCountry, String arrivalCountry) {

        /** Trajet publié : ses pays enregistrés, jamais redéduits du nom de la ville. */
        public static Route of(AnnouncementEntity trip) {
            return new Route(trip.getDepartureCity(), trip.getArrivalCity(),
                    TripCountryCodes.normalize(trip.getDepartureCountryCode()),
                    TripCountryCodes.normalize(trip.getArrivalCountryCode()));
        }

        /** Demande de colis : elle n'enregistre pas ses pays, ils se déduisent du référentiel des villes. */
        public static Route of(String departureCity, String arrivalCity,
                               Function<String, Optional<String>> countryLookup) {
            return new Route(departureCity, arrivalCity,
                    countryOf(departureCity, countryLookup), countryOf(arrivalCity, countryLookup));
        }

        boolean hasCountries() {
            return departureCountry != null && arrivalCountry != null;
        }
    }

    private CorridorProximity() {
    }

    /** Clé de comparaison d'une ville : ce qui précède la virgule, sans espaces autour, en minuscules. */
    public static String cityKey(String city) {
        return cityName(city).toLowerCase(Locale.ROOT);
    }

    /** Mêmes villes de départ et d'arrivée, à la casse et au pays près (« Paris, France »). */
    public static boolean sameCities(String departureA, String arrivalA, String departureB, String arrivalB) {
        return cityKey(departureA).equals(cityKey(departureB)) && cityKey(arrivalA).equals(cityKey(arrivalB));
    }

    /**
     * La ville qui diffère, ou vide si le trajet n'est pas proche : deux villes identiques, deux villes
     * différentes, un pays différent ou inconnu, ou un trajet à l'intérieur d'un seul pays (tout le pays
     * correspondrait).
     */
    public static Optional<Gap> gap(Route trip, Route request) {
        if (!trip.hasCountries() || !request.hasCountries()
                || !trip.departureCountry().equals(request.departureCountry())
                || !trip.arrivalCountry().equals(request.arrivalCountry())
                || trip.departureCountry().equals(trip.arrivalCountry())) {
            return Optional.empty();
        }
        boolean sameDeparture = cityKey(trip.departureCity()).equals(cityKey(request.departureCity()));
        boolean sameArrival = cityKey(trip.arrivalCity()).equals(cityKey(request.arrivalCity()));
        if (sameDeparture == sameArrival) {
            return Optional.empty();
        }
        return Optional.of(sameDeparture ? Gap.ARRIVAL : Gap.DEPARTURE);
    }

    private static String countryOf(String city, Function<String, Optional<String>> lookup) {
        return TripCountryCodes.resolve(null, cityName(city), lookup);
    }

    private static String cityName(String city) {
        if (city == null) {
            return "";
        }
        int comma = city.indexOf(',');
        return (comma >= 0 ? city.substring(0, comma) : city).strip();
    }
}
