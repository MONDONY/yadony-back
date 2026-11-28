package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.matching.AnnouncementEntity;

/**
 * Qui peut agir sur le suivi d'un trajet : le créateur de l'annonce OU son porteur (société et
 * porteurs). Le créateur garde toujours le droit de scanner, même quand un porteur est assigné :
 * la société peut reprendre la main. Un ancien porteur retiré de l'équipe garde {@code carrier_id}
 * tant qu'un colis lui a été remis, donc son droit de scanner la livraison.
 */
final class TrackingActors {

    private TrackingActors() {
    }

    static boolean canScan(AnnouncementEntity announcement, UserEntity user) {
        return isCreator(announcement, user) || isCarrier(announcement, user);
    }

    static boolean canRead(AnnouncementEntity announcement, UserEntity user) {
        return canScan(announcement, user);
    }

    /** Scanne en tant que porteur, et non en tant que créateur : seul ce cas exige un KYC et laisse une trace. */
    static boolean scansAsCarrierOnly(AnnouncementEntity announcement, UserEntity user) {
        return isCarrier(announcement, user) && !isCreator(announcement, user);
    }

    private static boolean isCreator(AnnouncementEntity a, UserEntity user) {
        return a.getTravelerId() != null && a.getTravelerId().equals(user.getId());
    }

    private static boolean isCarrier(AnnouncementEntity a, UserEntity user) {
        return a.getCarrierId() != null && a.getCarrierId().equals(user.getId());
    }
}
