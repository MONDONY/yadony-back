package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.events.ExternalDeliveryQuestionEvent;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Relance push de la question « Avez-vous livré le colis de X ? » des colis hors Yadony, toutes les 15 minutes : pour
 * chaque colis arrivé dont l'échéance ({@code delivery_question_due_at}) est passée et qui n'a pas encore été poussé
 * pour cette échéance, un {@link ExternalDeliveryQuestionEvent} part vers le créateur du trajet et son porteur.
 *
 * <p>Idempotent : l'instant du push ({@code delivery_question_notified_at}) est écrit dans la même transaction que
 * l'événement, et un colis n'est repris que si ce push date d'avant son échéance. « Pas encore » repousse l'échéance,
 * ce qui rouvre une relance ; un colis livré, rendu ou anonymisé n'est plus lu. <b>Pas</b> de {@code @Transactional}
 * ici : chaque colis vit dans sa propre transaction, sous le verrou de sa ligne, et une erreur n'arrête pas les
 * autres. Cron externalisé ({@code yadony.external-parcels.cron}), {@code "-"} en profil test. Drapeau éteint : rien.
 *
 * <p>Aucun balayage des colis encore chez le voyageur : la question ne se pose qu'après l'arrivée.
 */
@Component
public class ExternalDeliveryQuestionScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExternalDeliveryQuestionScheduler.class);

    /** Colis traités par passage ; le reste attend le passage suivant (15 minutes). */
    static final int BATCH_SIZE = 500;

    private final ExternalParcelRepository parcels;
    private final TripPort trips;
    private final ExternalParcelsProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate newTransaction;

    public ExternalDeliveryQuestionScheduler(ExternalParcelRepository parcels, TripPort trips,
                                             ExternalParcelsProperties properties,
                                             ApplicationEventPublisher eventPublisher,
                                             PlatformTransactionManager transactionManager) {
        this.parcels = parcels;
        this.trips = trips;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(cron = "${yadony.external-parcels.cron:0 0/15 * * * *}", zone = "UTC")
    public void run() {
        runAt(Instant.now());
    }

    /** Un passage, à l'instant {@code now} : testable sans dépendre de l'horloge. */
    void runAt(Instant now) {
        if (!properties.enabled()) {
            return;
        }
        LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        List<UUID> due;
        try {
            due = parcels.findIdsToAsk(at, PageRequest.of(0, BATCH_SIZE));
        } catch (RuntimeException e) {
            log.error("Question de livraison des colis hors Yadony, lecture des colis dus échouée : {}", e.toString());
            return;
        }
        for (UUID id : due) {
            try {
                newTransaction.executeWithoutResult(status -> ask(id, at));
            } catch (RuntimeException e) {
                log.error("Question de livraison du colis hors Yadony {} échouée : {}", id, e.toString());
            }
        }
    }

    /** Sous le verrou du colis : relit l'état (un colis répondu entre-temps n'est plus interrogé), marque, publie. */
    private void ask(UUID parcelId, LocalDateTime at) {
        ExternalParcelEntity parcel = parcels.findByIdForUpdate(parcelId).orElse(null);
        if (parcel == null || !stillToAsk(parcel, at)) {
            return;
        }
        parcel.setDeliveryQuestionNotifiedAt(at);
        parcels.save(parcel);
        List<UUID> recipients = recipients(parcel.getAnnouncementId());
        if (recipients.isEmpty()) {
            return;
        }
        eventPublisher.publishEvent(new ExternalDeliveryQuestionEvent(parcel.getId(), parcel.getAnnouncementId(),
                parcel.getTrackingNumber(), firstName(parcel.getSenderName()), recipients));
    }

    private static boolean stillToAsk(ExternalParcelEntity parcel, LocalDateTime at) {
        LocalDateTime dueAt = parcel.getDeliveryQuestionDueAt();
        if (parcel.getStatus() != ExternalParcelStatus.ARRIVED || parcel.getAnonymizedAt() != null
                || dueAt == null || dueAt.isAfter(at)) {
            return false;
        }
        LocalDateTime notifiedAt = parcel.getDeliveryQuestionNotifiedAt();
        return notifiedAt == null || notifiedAt.isBefore(dueAt);
    }

    /** Créateur du trajet et porteur éventuel, sans doublon ; jamais un magasinier. */
    private List<UUID> recipients(UUID announcementId) {
        Optional<TripView> trip = trips.findForPublicPage(announcementId);
        List<UUID> recipients = new ArrayList<>(2);
        trip.ifPresent(t -> {
            recipients.add(t.creatorId());
            if (t.carrierIdOrNull() != null && !t.carrierIdOrNull().equals(t.creatorId())) {
                recipients.add(t.carrierIdOrNull());
            }
        });
        return recipients;
    }

    /** Premier mot du nom saisi : « Awa Diallo » donne « Awa ». Nul sans nom lisible. */
    static String firstName(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        return fullName.trim().split("\\s+")[0];
    }
}
