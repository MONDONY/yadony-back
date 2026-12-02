package com.yadony.api.company;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.TripTimezones;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;

/**
 * Règle unique de l'état du porteur d'un trajet, lue par la fiche, la recherche et le rappel planifié.
 * Statique, {@code now} en paramètre : déterministe, indépendante de l'horloge du serveur.
 */
public final class CarrierStates {

    private CarrierStates() {}

    /**
     * {@code ASSIGNED} dès qu'un porteur est associé ; sinon, pour un trajet de société seulement,
     * {@code COMPANY_FALLBACK} quand le départ est à moins de {@code deadlineHours} (ou passé, ou que le voyageur
     * a dit « je pars »), {@code PENDING} avant. {@code null} pour un trajet ordinaire sans porteur : sa réponse
     * ne change pas.
     *
     * @param creatorIsCompany le créateur ({@code travelerId}) est une société ({@link CompanyPolicy#isCompany})
     */
    public static CarrierState of(AnnouncementEntity a, boolean creatorIsCompany, Instant now, int deadlineHours) {
        if (a.getCarrierId() != null) {
            return CarrierState.ASSIGNED;
        }
        if (!creatorIsCompany) {
            return null;
        }
        Instant departure = departureInstant(a);
        boolean deadlineReached = a.getDepartedAt() != null
                || (departure != null && !departure.isAfter(now.plus(Duration.ofHours(deadlineHours))));
        return deadlineReached ? CarrierState.COMPANY_FALLBACK : CarrierState.PENDING;
    }

    /**
     * Date et heure de départ dans le fuseau du trajet ; sans heure, le début du jour de départ (l'échéance
     * tombe plus tôt, jamais plus tard). {@code null} sans date.
     */
    static Instant departureInstant(AnnouncementEntity a) {
        if (a.getDepartureDate() == null) {
            return null;
        }
        LocalTime time = a.getDepartureTime() != null ? a.getDepartureTime() : LocalTime.MIDNIGHT;
        return a.getDepartureDate().atTime(time).atZone(TripTimezones.zoneOf(a.getTimezone())).toInstant();
    }
}
