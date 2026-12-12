package com.yadony.api.shopping;

import com.yadony.api.matching.BidStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Rattrapage horaire du report des colis achat en ligne, quand le report au départ ({@link ShoppingDepartureListener})
 * s'est perdu : échec de la transaction d'un colis, arrêt de l'appli entre le commit du départ et l'écouteur. Deux
 * passes, idempotentes :
 * <ol>
 *   <li>les colis {@code ACCEPTED} d'un trajet parti ({@code IN_PROGRESS} ou {@code COMPLETED}) qui ne sont pas reportés
 *       pour ce trajet sont reportés, par le même code que le départ ({@link ShoppingDeferralService}) : sans lui, un
 *       trajet resterait « En cours » et l'expéditeur qui annule paierait des frais indus ;</li>
 *   <li>les trajets {@code IN_PROGRESS} dont les seuls colis en vol sont des achats reportés sont proposés au contrôle
 *       de fin ({@code ShoppingTripCompletionCheckEvent}, écouté par {@code matching/}).</li>
 * </ol>
 * Une transaction neuve par colis ou par trajet : une erreur, journalisée avec l'identifiant et le type d'erreur seuls
 * (jamais son message, qui peut citer une adresse), ne bloque pas les autres. Tourne sans condition sur le drapeau {@code yadony.shopping.enabled} : l'exclusion tient au type du colis, un
 * achat déjà accepté reste protégé drapeau éteint. Cron {@code yadony.shopping.catch-up-cron} (« - » = jamais, tests).
 */
@Component
public class ShoppingDeferralCatchUpJob {

    private static final Logger log = LoggerFactory.getLogger(ShoppingDeferralCatchUpJob.class);

    /** Lot par passage : un incident qui laisse s'accumuler des colis ne doit pas faire durer un passage sans fin. */
    static final int BATCH_SIZE = 500;

    private final ShoppingParcelRepository parcels;
    private final ShoppingDeferralService deferral;

    public ShoppingDeferralCatchUpJob(ShoppingParcelRepository parcels, ShoppingDeferralService deferral) {
        this.parcels = parcels;
        this.deferral = deferral;
    }

    @Scheduled(cron = "${yadony.shopping.catch-up-cron:0 35 * * * *}", zone = "UTC")
    public void run() {
        catchUpAt(LocalDateTime.now(ZoneOffset.UTC));
    }

    /** Un passage complet, à l'instant {@code now} (journal). */
    public void catchUpAt(LocalDateTime now) {
        int deferred = 0;
        for (ShoppingParcelRepository.DeferralCandidate candidate :
                parcels.findDeferralCandidates(PageRequest.of(0, BATCH_SIZE))) {
            try {
                if (deferral.deferIfNeeded(candidate.getBidId(), candidate.getAnnouncementId())) {
                    deferred++;
                }
            } catch (RuntimeException e) {
                // Identifiant et type d'erreur seuls : le message d'une violation de contrainte cite la ligne entière.
                log.error("Shopping: rattrapage du report du colis {} impossible ({})", candidate.getBidId(),
                        e.getClass().getSimpleName());
            }
        }
        List<UUID> trips = parcels.findTripsHeldOnlyByDeferredParcels(List.copyOf(BidStatus.IN_FLIGHT),
                PageRequest.of(0, BATCH_SIZE));
        for (UUID tripId : trips) {
            try {
                deferral.requestCompletionCheck(tripId);
            } catch (RuntimeException e) {
                log.error("Shopping: contrôle de fin du trajet {} impossible ({})", tripId,
                        e.getClass().getSimpleName());
            }
        }
        if (deferred > 0) {
            log.info("Shopping: rattrapage du {} : {} colis reporté(s)", now, deferred);
        }
        // Passe 2 : un trajet qui revient chaque heure tant que son contrôle de fin n'aboutit pas ne mérite pas l'INFO.
        if (!trips.isEmpty()) {
            log.debug("Shopping: rattrapage du {} : {} trajet(s) à terminer", now, trips.size());
        }
    }
}
