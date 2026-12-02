package com.yadony.api.company;

import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.company.events.CarrierAssignedEvent;
import com.yadony.api.company.events.CarrierRemovedEvent;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Notifications du porteur, envoyées après la validation de la transaction : une création annulée n'envoie rien.
 * Au porteur (confié, retiré, trajet annulé) et aux expéditeurs déjà engagés quand le porteur de leur trajet change.
 */
@Component
class CarrierNotificationListener {

    private final CarrierNotifications notifications;
    private final AnnouncementRepository announcements;

    CarrierNotificationListener(CarrierNotifications notifications, AnnouncementRepository announcements) {
        this.notifications = notifications;
        this.announcements = announcements;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onAssigned(CarrierAssignedEvent event) {
        announcements.findById(event.announcementId()).ifPresent(trip -> {
            if (event.notifyCarrier()) {
                notifications.carrierAssigned(event.carrierId(), event.companyId(), trip);
            }
            // Remplacé, ou premier porteur associé après des réservations (le voyageur affiché change) : ceux qui
            // ont déjà réservé doivent le savoir. Sans colis engagé, personne n'est notifié.
            notifications.sendersCarrierChanged(trip);
        });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onRemoved(CarrierRemovedEvent event) {
        announcements.findById(event.announcementId()).ifPresent(trip -> {
            if (event.notifyCarrier()) {
                notifications.carrierRemoved(event.carrierId(), trip);
            }
            // Remplacé : l'événement d'assignation qui suit prévient les expéditeurs, une seule fois.
            if (!event.replaced()) {
                notifications.sendersCarrierChanged(trip);
            }
        });
    }

    /** Le trajet annulé était porté par un membre de l'équipe : il en est informé. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onTripCancelled(TripCancelledEvent event) {
        announcements.findById(event.getAnnouncementId()).ifPresent(trip -> {
            // TripCancelledEvent part aussi pour un seul colis (après remise, report refusé) : seul un trajet
            // réellement annulé concerne le porteur.
            if (trip.getStatus() == AnnouncementStatus.CANCELLED && trip.getCarrierId() != null
                    && !trip.getCarrierId().equals(trip.getTravelerId())) {
                notifications.carrierTripCancelled(trip.getCarrierId(), trip);
            }
        });
    }
}
