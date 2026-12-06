package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.declaration.PendingExternalQuestions;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Les questions de livraison dues vues par la liste « à confirmer » ({@link PendingExternalQuestions}) : colis arrivés
 * dont l'échéance est passée, sur les trajets que le compte a créés ou porte. Un magasinier n'est jamais interrogé.
 * Lecture inversée, trois requêtes quel que soit le nombre de colis : d'abord les trajets qui ont une question due
 * (petit ensemble, index partiel), puis ceux de ces trajets que le compte a créés ou porte ({@link TripPort}, jamais
 * tous les trajets du compte), puis les colis dus de ces trajets, plafonnés à {@link #MAX_QUESTIONS} : l'écran
 * bloquant les pose une par une, la plus ancienne d'abord.
 */
@Component
class PendingExternalQuestionsAdapter implements PendingExternalQuestions {

    static final int MAX_QUESTIONS = 100;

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

    @Override
    @Transactional(readOnly = true)
    public List<Question> pendingFor(UUID userId, LocalDateTime now) {
        if (!properties.enabled()) {
            return List.of();
        }
        List<UUID> dueTrips = parcels.findAnnouncementIdsWithQuestionDue(now);
        if (dueTrips.isEmpty()) {
            return List.of();
        }
        List<UUID> announcementIds = trips.announcementIdsOfCreatorOrCarrier(userId, dueTrips);
        if (announcementIds.isEmpty()) {
            return List.of();
        }
        return parcels.findQuestionsDue(announcementIds, now, PageRequest.of(0, MAX_QUESTIONS)).stream()
                .map(p -> new Question(p.getId(), p.getAnnouncementId(), p.getTrackingNumber(), p.getSenderName(),
                        p.getRecipientName(), p.getContentCategory(), p.getWeightKg(), p.getDeliveryQuestionDueAt()))
                .toList();
    }
}
