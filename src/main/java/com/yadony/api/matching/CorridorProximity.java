package com.yadony.api.matching;

import com.yadony.api.requests.entity.PackageRequestEntity;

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

    /** Deux villes et leurs pays ISO-2 (nuls quand ils sont inconnus). */
    public record Route(String departureCity, String arrivalCity, String departureCountry, String arrivalCountry) {

        /** Trajet publié : ses pays enregistrés, jamais redéduits du nom de la ville. */
        public static Route of(AnnouncementEntity trip) {
            return new Route(trip.getDepartureCity(), trip.getArrivalCity(),
                    TripCountryCodes.normalize(trip.getDepartureCountryCode()),
                    TripCountryCodes.normalize(trip.getArrivalCountryCode()));
        }

        /**
         * Demande de colis : les pays choisis par l'expéditeur, sinon (ancienne app, demande d'avant V452)
         * déduits du nom de la ville dans le référentiel.
         */
        public static Route of(PackageRequestEntity request, Function<String, Optional<String>> countryLookup) {
            return new Route(request.getDepartureCity(), request.getArrivalCity(),
                    countryOf(request.getDepartureCountryCode(), request.getDepartureCity(), countryLookup),
                    countryOf(request.getArrivalCountryCode(), request.getArrivalCity(), countryLookup));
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
     * Faux aussi quand les deux villes sont identiques (ce n'est pas « proche », c'est le même trajet), quand
     * un pays est inconnu, ou pour un trajet à l'intérieur d'un seul pays (tout le pays correspondrait).
     */
    public static boolean isNearby(Route trip, Route request) {
        if (!trip.hasCountries() || !request.hasCountries()
                || !trip.departureCountry().equals(request.departureCountry())
                || !trip.arrivalCountry().equals(request.arrivalCountry())
                || trip.departureCountry().equals(trip.arrivalCountry())) {
            return false;
        }
        boolean sameDeparture = cityKey(trip.departureCity()).equals(cityKey(request.departureCity()));
        boolean sameArrival = cityKey(trip.arrivalCity()).equals(cityKey(request.arrivalCity()));
        return sameDeparture != sameArrival;
    }

    private static String countryOf(String chosen, String city, Function<String, Optional<String>> lookup) {
        return TripCountryCodes.resolve(chosen, cityName(city), lookup);
    }

    private static String cityName(String city) {
        if (city == null) {
            return "";
        }
        int comma = city.indexOf(',');
        return (comma >= 0 ? city.substring(0, comma) : city).strip();
    }
}
