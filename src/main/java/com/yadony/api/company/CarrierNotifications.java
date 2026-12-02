package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.notifications.NotificationCaps;
import com.yadony.api.notifications.NotificationDispatcher;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Textes et envoi des notifications du porteur d'un trajet de société, pour le porteur, la société et les expéditeurs. */
@Component
class CarrierNotifications {

    /** Colis engagés sur le trajet : l'expéditeur est concerné par un changement de porteur. */
    static final Set<BidStatus> COMMITTED = EnumSet.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
            BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT);

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CarrierNotifications.class);

    private final NotificationDispatcher notifications;
    private final UserRepository users;
    private final BidRepository bids;

    CarrierNotifications(NotificationDispatcher notifications, UserRepository users, BidRepository bids) {
        this.notifications = notifications;
        this.users = users;
        this.bids = bids;
    }

    void carrierAssigned(UUID carrierId, UUID companyId, AnnouncementEntity trip) {
        String company = users.findById(companyId).map(CarrierAssignmentService::companyName).orElse("?");
        send(carrierId, "carrier-assigned", "CARRIER_ASSIGNED", trip.getId(),
                NotificationCaps.truncateAtWord(company, 20), trip.getArrivalCity());
    }

    void carrierRemoved(UUID carrierId, AnnouncementEntity trip) {
        send(carrierId, "carrier-removed", "CARRIER_REMOVED", trip.getId(), trip.getArrivalCity());
    }

    void carrierTripCancelled(UUID carrierId, AnnouncementEntity trip) {
        send(carrierId, "carrier-cancelled", "CARRIER_TRIP_CANCELLED", trip.getId(), trip.getArrivalCity());
    }

    /** Une notification par expéditeur ayant un colis engagé sur ce trajet. */
    void sendersCarrierChanged(AnnouncementEntity trip) {
        for (UUID senderId : bids.findDistinctSenderIdsByAnnouncementIdAndStatusIn(trip.getId(), COMMITTED)) {
            try {
                send(senderId, "carrier-changed", "CARRIER_CHANGED", trip.getId(), trip.getArrivalCity());
            } catch (RuntimeException e) {
                // Un destinataire en échec ne prive pas les suivants.
                log.warn("Notification de changement de porteur non envoyée (trajet {}) : {}", trip.getId(),
                        e.getClass().getSimpleName());
            }
        }
    }

    /** La société apprend qu'un membre ne porte plus {@code count} de ses trajets. Rien si {@code count} est nul. */
    void companyDetached(UUID companyId, UUID memberId, int count) {
        if (count <= 0) {
            return;
        }
        String member = users.findById(memberId).map(UserEntity::publicDisplayName).orElse("?");
        send(companyId, "carrier-detached", "COMPANY_CARRIER_DETACHED", null,
                NotificationCaps.truncateAtWord(member, 20), String.valueOf(count));
    }

    void companyReminder(UUID companyId, AnnouncementEntity trip) {
        send(companyId, "carrier-reminder", "COMPANY_CARRIER_REMINDER", trip.getId(), trip.getArrivalCity());
    }

    void companyFallback(UUID companyId, AnnouncementEntity trip) {
        send(companyId, "carrier-fallback", "COMPANY_CARRIER_FALLBACK", trip.getId(), trip.getArrivalCity());
    }

    /** La société apprend qu'elle n'est plus une société ; ses porteurs finissent leurs trajets en cours. */
    void companyStatusLost(UUID companyId) {
        send(companyId, "company-status-lost", "COMPANY_STATUS_LOST", null);
    }

    /** Un porteur apprend que la société qui lui a confié des trajets n'en est plus une ; ses trajets continuent. */
    void carrierCompanyStatusLost(UUID carrierId, UUID companyId) {
        String company = users.findById(companyId).map(UserEntity::publicDisplayName).orElse("?");
        send(carrierId, "carrier-company-status-lost", "CARRIER_COMPANY_STATUS_LOST", null,
                NotificationCaps.truncateAtWord(company, 14));
    }

    private void send(UUID userId, String key, String type, UUID announcementId, Object... args) {
        Messages m = notifications.messagesFor(userId);
        Map<String, String> data = announcementId == null
                ? Map.of("type", type) : Map.of("type", type, "announcementId", announcementId.toString());
        notifications.notifyUser(userId, m.get("notification." + key + ".title"),
                m.get("notification." + key + ".body", args), data);
    }
}
