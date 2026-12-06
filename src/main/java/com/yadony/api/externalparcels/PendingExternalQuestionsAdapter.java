package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.declaration.PendingExternalQuestions;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Les questions de livraison dues vues par la liste « à confirmer » ({@link PendingExternalQuestions}) : colis arrivés
 * dont l'échéance est passée, sur les trajets que le compte a créés ou porte. Un magasinier n'est jamais interrogé.
 *
 * <p>Le travail dépend des trajets du lecteur, jamais de l'arriéré des autres comptes (questions sans réponse, qui
 * n'expirent pas) : au plus trois requêtes bornées. (a) Les colis dus dont le compte a créé le trajet (copie
 * {@code trip_creator_id}, index partiel), {@link #MAX_QUESTIONS} au plus ; (b) les trajets qu'il porte
 * ({@link TripPort#announcementIdsCarriedBy}, bornés par le port), puis leurs colis dus, {@link #MAX_QUESTIONS} au plus.
 * Fusion sans doublon (un créateur qui porte son propre trajet), tri par échéance puis colis, plafond
 * {@link #MAX_QUESTIONS} : l'écran bloquant les pose une par une, la plus ancienne d'abord.
 */
@Component
class PendingExternalQuestionsAdapter implements PendingExternalQuestions {

    static final int MAX_QUESTIONS = 50;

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
        PageRequest firstQuestions = PageRequest.of(0, MAX_QUESTIONS);
        List<ExternalParcelEntity> asCreator = parcels.findQuestionsDueForTripCreator(userId, now, firstQuestions);
        List<UUID> carried = trips.announcementIdsCarriedBy(userId);
        List<ExternalParcelEntity> asCarrier = carried.isEmpty() ? List.of()
                : parcels.findQuestionsDue(carried, now, firstQuestions);
        Map<UUID, ExternalParcelEntity> merged = new LinkedHashMap<>();
        Stream.concat(asCreator.stream(), asCarrier.stream()).forEach(p -> merged.putIfAbsent(p.getId(), p));
        return merged.values().stream()
                .sorted(Comparator.comparing(ExternalParcelEntity::getDeliveryQuestionDueAt)
                        .thenComparing(ExternalParcelEntity::getId))
                .limit(MAX_QUESTIONS)
                .map(p -> new Question(p.getId(), p.getAnnouncementId(), p.getTrackingNumber(), p.getSenderName(),
                        p.getRecipientName(), p.getContentCategory(), p.getWeightKg(), p.getDeliveryQuestionDueAt()))
                .toList();
    }
}
