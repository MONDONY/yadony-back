package com.yadony.api.externalparcels;

import com.yadony.api.matching.events.TripArrivedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Arrivée du trajet ({@link TripArrivedEvent} : « mark-arrived », « Je suis arrivé » avec ou sans magasin d'arrivée) :
 * les colis hors Yadony encore chez le voyageur passent {@code ARRIVED} ({@link ExternalParcelService#arriveWithTrip}).
 * Un colis Yadony lu seul au magasin d'arrivée ({@link TripArrivedEvent#isWholeTrip()} faux) ne les touche pas : au
 * magasin, chaque colis se lit un par un, sinon un colis manquant serait déclaré arrivé. Les cibles de l'événement (colis Yadony) ne servent pas ici : un
 * trajet qui ne porte que des colis hors Yadony publie l'événement sans cible.
 *
 * <p>Après le commit, dans sa propre transaction (comme {@code matching/StoreArrivalTripListener}) : un échec ici
 * ne défait jamais l'arrivée des colis payés. Il est journalisé ; les colis restés chez le voyageur se marquent
 * arrivés un par un ({@code POST /external-parcels/{id}/arrive}) ou au « Je suis arrivé » suivant.
 *
 * <p>Asynchrone : un écouteur synchrone après commit tourne pendant que la requête d'arrivée tient encore sa connexion
 * (l'EntityManager ne la rend qu'après les rappels de fin de transaction), et la transaction {@code REQUIRES_NEW} en
 * demandait une seconde. Pool saturé, l'attente expirait (5 s) et les colis restaient chez le voyageur, sans question
 * de livraison. Ici, le fil de l'écouteur n'attend une connexion qu'en n'en tenant aucune. Garde :
 * {@code ExternalDeliveryQuestionIT.OneFreeConnection}.
 */
@Component
class TripArrivedListener {

    private static final Logger log = LoggerFactory.getLogger(TripArrivedListener.class);

    private final ExternalParcelService service;

    TripArrivedListener(ExternalParcelService service) {
        this.service = service;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTripArrived(TripArrivedEvent event) {
        if (!event.isWholeTrip()) {
            return;
        }
        try {
            service.arriveWithTrip(event.getAnnouncementId());
        } catch (RuntimeException e) {
            log.error("Arrivée des colis hors Yadony du trajet {} en échec : {}", event.getAnnouncementId(),
                    e.getMessage(), e);
        }
    }
}
