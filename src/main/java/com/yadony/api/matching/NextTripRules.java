package com.yadony.api.matching;

import com.yadony.api.cancellation.CancellationGuard;

import java.time.Clock;

/**
 * Un colis resté à quai peut-il passer sur un autre trajet du même voyageur ? Même transport (avion), même ville
 * d'arrivée (le destinataire y retire son colis), même pays de départ (le colis est déjà chez le voyageur), même devise
 * (le prix convenu ne se convertit pas). La place restante se juge à part ({@link TripCapacity}).
 */
public final class NextTripRules {

    private NextTripRules() {
    }

    /**
     * @param current   trajet d'où vient le colis
     * @param candidate autre trajet proposé, quel que soit son voyageur
     * @param clock     heure du contrôle de départ
     */
    public static boolean possible(AnnouncementEntity current, AnnouncementEntity candidate, Clock clock) {
        if (current == null || candidate == null || candidate.getId().equals(current.getId())
                || !candidate.getTravelerId().equals(current.getTravelerId())) {
            return false;
        }
        boolean open = candidate.getStatus() == AnnouncementStatus.ACTIVE
                || candidate.getStatus() == AnnouncementStatus.FULL;
        // Trajet dédié à une demande privée, dépublié, ou de société avec un magasin : rien à y ajouter de cette façon.
        return open && !candidate.isHidden() && candidate.getLinkedPackageRequestId() == null
                && candidate.getDepartureStoreId() == null && candidate.getArrivalStoreId() == null
                && candidate.getTransportMode() == TransportMode.PLANE
                && !CancellationGuard.hasDeparted(candidate, clock)
                && sameText(current.getCurrency(), candidate.getCurrency())
                && TripLegRules.sameCity(current.getArrivalCity(), candidate.getArrivalCity())
                && compatible(current.getArrivalCountryCode(), candidate.getArrivalCountryCode())
                && compatible(current.getDepartureCountryCode(), candidate.getDepartureCountryCode());
    }

    /** Deux codes pays connus doivent être égaux ; un trajet ancien sans code ne bloque pas. */
    private static boolean compatible(String a, String b) {
        return a == null || b == null || sameText(a, b);
    }

    private static boolean sameText(String a, String b) {
        return a != null && b != null && a.strip().equalsIgnoreCase(b.strip());
    }
}
