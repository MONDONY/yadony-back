package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.ExternalParcelRepository.QuestionDueTrip;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.declaration.PendingExternalQuestions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Les questions de livraison dues vues par la liste « à confirmer » ({@link PendingExternalQuestions}) : colis arrivés
 * dont l'échéance est passée, sur les trajets que le compte a créés ou porte. Un magasinier n'est jamais interrogé.
 * Lecture inversée : les trajets qui ont une question due (index partiel), lus par pages de {@link #PAGE_SIZE} dans
 * l'ordre (échéance la plus ancienne, trajet) avec pagination par clé, chaque page réduite aussitôt aux trajets du
 * compte ({@link TripPort}, jamais tous les trajets du compte) ; puis les colis dus de ces trajets, plafonnés à
 * {@link #MAX_QUESTIONS} : l'écran bloquant les pose une par une, la plus ancienne d'abord.
 *
 * <p>Pas de plafond global avant le filtre par compte : une question sans réponse n'expire jamais, des trajets
 * abandonnés occuperaient sinon la fenêtre pour toujours et cacheraient les questions d'un autre compte. La lecture
 * s'arrête dès que le compte a {@link #MAX_QUESTIONS} trajets candidats (chacun porte au moins une question due, et
 * leur échéance la plus ancienne précède celle de tout trajet plus loin : les {@link #MAX_QUESTIONS} plus anciennes
 * questions sont donc parmi eux) ou quand les pages sont épuisées.
 */
@Component
class PendingExternalQuestionsAdapter implements PendingExternalQuestions {

    private static final Logger log = LoggerFactory.getLogger(PendingExternalQuestionsAdapter.class);

    static final int MAX_QUESTIONS = 50;
    /** Trajets lus par page de candidats, avant le filtre par compte. */
    static final int PAGE_SIZE = 500;
    /** Au-delà de ce nombre de pages lues pour un seul compte, l'arriéré mérite qu'on le regarde : WARN. */
    static final int WARN_AFTER_PAGES = 20;

    private final ExternalParcelRepository parcels;
    private final TripPort trips;
    private final ExternalParcelsProperties properties;

    PendingExternalQuestionsAdapter(ExternalParcelRepository parcels, TripPort trips,
                                    ExternalParcelsProperties properties) {
        this.parcels = parcels;
        this.trips = trips;
        this.properties = properties;
    }

    @Override
    public boolean enabled() {
        return properties.enabled();
    }

    /**
     * Transaction à part ({@code REQUIRES_NEW}) : la lecture est appelée depuis la transaction de la liste « à confirmer »
     * et une panne d'ici (SQL ou port des trajets) ne doit pas marquer cette transaction englobante rollback-only, sinon
     * le commit lève {@code UnexpectedRollbackException} (500) et la consultation des déclarations est annulée malgré
     * l'isolement de l'appelant. Coût : une seconde connexion pendant la lecture.
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<Question> pendingFor(UUID userId, LocalDateTime now) {
        if (!properties.enabled()) {
            return List.of();
        }
        Set<UUID> announcementIds = new LinkedHashSet<>();
        int pages = 0;
        List<QuestionDueTrip> page = parcels.findTripsWithQuestionDue(now, PageRequest.of(0, PAGE_SIZE));
        while (!page.isEmpty()) {
            pages++;
            announcementIds.addAll(trips.announcementIdsOfCreatorOrCarrier(userId,
                    page.stream().map(QuestionDueTrip::getAnnouncementId).toList()));
            if (announcementIds.size() >= MAX_QUESTIONS || page.size() < PAGE_SIZE) {
                break;
            }
            QuestionDueTrip last = page.get(page.size() - 1);
            page = parcels.findTripsWithQuestionDueAfter(now, last.getMinDue(), last.getAnnouncementId(),
                    PageRequest.of(0, PAGE_SIZE));
        }
        if (pages > WARN_AFTER_PAGES) {
            log.warn("[ExternalParcels] questions de livraison : {} pages de {} trajets lues pour un compte "
                    + "(arriéré de questions sans réponse à examiner)", pages, PAGE_SIZE);
        }
        if (announcementIds.isEmpty()) {
            return List.of();
        }
        return parcels.findQuestionsDue(announcementIds, now, PageRequest.of(0, MAX_QUESTIONS)).stream()
                .map(p -> new Question(p.getId(), p.getAnnouncementId(), p.getTrackingNumber(), p.getSenderName(),
                        p.getRecipientName(), p.getContentCategory(), p.getWeightKg(), p.getDeliveryQuestionDueAt()))
                .toList();
    }
}
