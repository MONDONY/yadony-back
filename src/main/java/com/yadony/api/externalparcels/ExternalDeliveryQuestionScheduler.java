package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.ExternalParcelRepository.ParcelToAsk;
import com.yadony.api.externalparcels.events.ExternalDeliveryQuestionEvent;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import com.yadony.api.tracking.declaration.ReminderSchedule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Relance push de la question « livré ? » des colis hors Yadony, toutes les 15 minutes : les colis arrivés dont
 * l'échéance ({@code delivery_question_due_at}) est passée et qui n'ont pas encore été poussés pour cette échéance sont
 * regroupés par trajet, et un seul {@link ExternalDeliveryQuestionEvent} part par trajet (« N colis à confirmer »), vers
 * le créateur du trajet et son porteur (s'il voit encore ce trajet dans sa liste « à confirmer ») : jamais un push par
 * colis.
 *
 * <p>Pause de nuit : la même que les relances des déclarations ({@code yadony.handover-declarations.quiet-start} /
 * {@code quiet-end}, {@link ReminderSchedule#outOfQuietHours}), à l'heure locale du lieu d'arrivée. Pendant la pause,
 * rien n'est marqué ni poussé : le premier passage après la pause porte le push.
 *
 * <p>Idempotent : l'instant du push ({@code delivery_question_notified_at}) est écrit sur chaque colis compté, dans la
 * même transaction que l'événement, et un colis n'est repris que si ce push date d'avant son échéance. « Pas encore »
 * repousse l'échéance, ce qui rouvre une relance ; un colis livré, rendu ou anonymisé n'est plus lu. <b>Pas</b> de
 * {@code @Transactional} ici : chaque trajet vit dans sa propre transaction, ses colis relus sous le verrou de leur
 * ligne, et une erreur n'arrête pas les autres trajets. Cron externalisé ({@code yadony.external-parcels.cron}),
 * {@code "-"} en profil test. Drapeau éteint : rien.
 *
 * <p>Aucun balayage des colis encore chez le voyageur : la question ne se pose qu'après l'arrivée.
 */
@Component
public class ExternalDeliveryQuestionScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExternalDeliveryQuestionScheduler.class);

    /** Colis lus par passage ; le reste attend le passage suivant (15 minutes). */
    static final int BATCH_SIZE = 500;

    private final ExternalParcelRepository parcels;
    private final TripPort trips;
    private final ExternalParcelsProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate newTransaction;
    private final LocalTime quietStart;
    private final LocalTime quietEnd;

    public ExternalDeliveryQuestionScheduler(ExternalParcelRepository parcels, TripPort trips,
                                             ExternalParcelsProperties properties,
                                             ApplicationEventPublisher eventPublisher,
                                             PlatformTransactionManager transactionManager,
                                             @Value("${yadony.handover-declarations.quiet-start:22:00}") String quietStart,
                                             @Value("${yadony.handover-declarations.quiet-end:07:00}") String quietEnd) {
        this.parcels = parcels;
        this.trips = trips;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.quietStart = LocalTime.parse(quietStart);
        this.quietEnd = LocalTime.parse(quietEnd);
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
        List<ParcelToAsk> due;
        try {
            due = parcels.findToAsk(at, PageRequest.of(0, BATCH_SIZE));
        } catch (RuntimeException e) {
            log.error("Question de livraison des colis hors Yadony, lecture des colis dus échouée : {}", e.toString());
            return;
        }
        Map<UUID, List<UUID>> byTrip = new LinkedHashMap<>();
        for (ParcelToAsk p : due) {
            byTrip.computeIfAbsent(p.getAnnouncementId(), k -> new ArrayList<>()).add(p.getId());
        }
        byTrip.forEach((announcementId, parcelIds) -> {
            try {
                newTransaction.executeWithoutResult(status -> askTrip(announcementId, parcelIds, at));
            } catch (RuntimeException e) {
                log.error("Question de livraison des colis hors Yadony du trajet {} échouée : {}", announcementId,
                        e.toString());
            }
        });
    }

    /**
     * Hors pause de nuit : relit chaque colis sous son verrou (un colis répondu entre-temps n'est plus compté), marque
     * les colis encore à interroger, puis publie un seul événement pour le trajet.
     */
    private void askTrip(UUID announcementId, List<UUID> parcelIds, LocalDateTime at) {
        Optional<TripView> trip = trips.findForPublicPage(announcementId);
        if (trip.isPresent() && !ReminderSchedule.outOfQuietHours(at, trips.arrivalZone(announcementId), quietStart,
                quietEnd).equals(at)) {
            return;
        }
        List<UUID> asked = new ArrayList<>(parcelIds.size());
        for (UUID parcelId : parcelIds.stream().sorted().toList()) {
            ExternalParcelEntity parcel = parcels.findByIdForUpdate(parcelId).orElse(null);
            if (parcel == null || !stillToAsk(parcel, at)) {
                continue;
            }
            parcel.setDeliveryQuestionNotifiedAt(at);
            parcels.save(parcel);
            asked.add(parcel.getId());
        }
        List<UUID> recipients = recipients(announcementId, trip);
        if (asked.isEmpty() || recipients.isEmpty()) {
            return;
        }
        eventPublisher.publishEvent(new ExternalDeliveryQuestionEvent(announcementId,
                trip.map(TripView::arrivalCity).orElse(null), asked, recipients));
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

    /**
     * Créateur du trajet et porteur éventuel, sans doublon ; jamais un magasinier. Le porteur seulement si le trajet est
     * dans la fenêtre qu'il voit dans sa liste « à confirmer » ({@link TripPort#announcementIdsCarriedBy} : départ
     * depuis 90 jours au plus, 200 trajets au plus), la même source que {@code PendingExternalQuestionsAdapter} : pas
     * de push vers une question qu'il ne verrait pas. Au-delà, la question reste posée au créateur seul.
     */
    private List<UUID> recipients(UUID announcementId, Optional<TripView> trip) {
        List<UUID> recipients = new ArrayList<>(2);
        trip.ifPresent(t -> {
            recipients.add(t.creatorId());
            UUID carrier = t.carrierIdOrNull();
            if (carrier != null && !carrier.equals(t.creatorId())
                    && trips.announcementIdsCarriedBy(carrier).contains(announcementId)) {
                recipients.add(carrier);
            }
        });
        return recipients;
    }
}
