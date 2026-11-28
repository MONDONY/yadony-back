package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import org.springframework.http.HttpStatus;

/**
 * Qui peut agir sur le suivi d'un trajet : le créateur de l'annonce OU son porteur (société et
 * porteurs). Le créateur garde toujours le droit de scanner, même quand un porteur est assigné :
 * la société peut reprendre la main. Un ancien porteur retiré de l'équipe garde {@code carrier_id}
 * tant qu'un colis lui a été remis, donc son droit de scanner la livraison.
 */
public final class TrackingActors {

    private TrackingActors() {
    }

    public static boolean canScan(AnnouncementEntity announcement, UserEntity user) {
        return isCreator(announcement, user) || isCarrier(announcement, user);
    }

    public static boolean canRead(AnnouncementEntity announcement, UserEntity user) {
        return canScan(announcement, user);
    }

    /** Scanne en tant que porteur, et non en tant que créateur : seul ce cas exige un KYC et laisse une trace. */
    public static boolean scansAsCarrierOnly(AnnouncementEntity announcement, UserEntity user) {
        return isCarrier(announcement, user) && !isCreator(announcement, user);
    }

    /**
     * Contrôle partagé de tout geste physique sur le colis (scan, photo, nouveau code) : le créateur ou le
     * porteur, sinon 403 ({@code forbiddenCode}, {@code forbiddenKey}). Le porteur non créateur doit en plus
     * avoir un KYC vérifié, sinon 403 {@code carrier-kyc-required}.
     */
    public static void assertCanScan(AnnouncementEntity announcement, UserEntity user,
                                     String forbiddenCode, String forbiddenKey) {
        if (!canScan(announcement, user)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, forbiddenCode, forbiddenKey);
        }
        if (scansAsCarrierOnly(announcement, user) && user.getKycStatus() != KycStatus.VERIFIED) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "carrier-kyc-required",
                    "problem.carrier-kyc-required.scan");
        }
    }

    private static boolean isCreator(AnnouncementEntity a, UserEntity user) {
        return a.getTravelerId() != null && a.getTravelerId().equals(user.getId());
    }

    private static boolean isCarrier(AnnouncementEntity a, UserEntity user) {
        return a.getCarrierId() != null && a.getCarrierId().equals(user.getId());
    }
}
