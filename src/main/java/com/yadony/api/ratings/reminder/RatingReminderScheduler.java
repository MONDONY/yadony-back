package com.yadony.api.ratings.reminder;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.UserZones;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.NotificationText;
import com.yadony.api.notifications.NotificationTexts;
import com.yadony.api.ratings.RatingRequestEntity;
import com.yadony.api.ratings.RatingRequestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Rappels J+1 et J+3 des avis à donner : au plus un push par noteur et par jour (rien pendant 20 h après le
 * précédent), dans sa plage horaire locale (sinon au passage suivant). Dès qu'une demande est due, le push couvre aussi
 * celles qui le deviendront dans les 24 h.
 *
 * <p>Une demande est due si elle est en attente, non suspendue, non échue, qu'il lui reste un rappel et que le délai
 * de ce rappel est passé depuis la dernière livraison. Le second rappel respecte en plus l'écart entre les deux délais
 * depuis le premier : un interrupteur allumé tard n'envoie pas les deux à une heure d'intervalle. Une demande que la
 * file des avis ne montre pas (autre partie supprimée ou bloquée, trajet ou colis disparus) n'est pas rappelée.
 *
 * <p>Les rappels d'un noteur sont réservés dans leur propre transaction (mise à jour conditionnelle : un avis donné
 * entre-temps n'est pas rappelé) AVANT l'envoi, qui part hors transaction : un échec n'arrête pas les autres noteurs
 * et ne rejoue aucun push. Cron externalisé, {@code "-"} en profil test.
 */
@Component
public class RatingReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(RatingReminderScheduler.class);
    static final String NOTIFICATION_TYPE = "RATING_REMINDER";
    /** Noteurs par page, parcourus par identifiant croissant. */
    static final int BATCH_SIZE = 200;
    /** Plafond de pages par passage ; le reste attend le suivant. */
    static final int MAX_PAGES = 50;
    private static final UUID FIRST = new UUID(0L, 0L);
    /** Silence après un rappel : sous 24 h, pour que le passage du lendemain à la même heure ne soit pas manqué. */
    static final Duration QUIET_PERIOD = Duration.ofHours(20);
    /** Les demandes dues d'ici là partent dans le même push. */
    static final Duration GROUPING_HORIZON = Duration.ofHours(24);

    private final RatingRequestRepository requestRepository;
    private final UserRepository userRepository;
    private final AnnouncementRepository announcementRepository;
    private final BidRepository bidRepository;
    private final BlockVisibility blockVisibility;
    private final NotificationDispatcher notificationDispatcher;
    private final AuditService auditService;
    private final TransactionTemplate tx;
    private final RatingReminderProperties properties;
    private final Clock clock;
    private final int batchSize;

    @Autowired
    public RatingReminderScheduler(RatingRequestRepository requestRepository, UserRepository userRepository,
                                   AnnouncementRepository announcementRepository, BidRepository bidRepository,
                                   BlockVisibility blockVisibility, NotificationDispatcher notificationDispatcher,
                                   AuditService auditService, PlatformTransactionManager transactionManager,
                                   RatingReminderProperties properties, Clock clock) {
        this(requestRepository, userRepository, announcementRepository, bidRepository, blockVisibility,
                notificationDispatcher, auditService, transactionManager, properties, clock, BATCH_SIZE);
    }

    RatingReminderScheduler(RatingRequestRepository requestRepository, UserRepository userRepository,
                            AnnouncementRepository announcementRepository, BidRepository bidRepository,
                            BlockVisibility blockVisibility, NotificationDispatcher notificationDispatcher,
                            AuditService auditService, PlatformTransactionManager transactionManager,
                            RatingReminderProperties properties, Clock clock, int batchSize) {
        this.requestRepository = requestRepository;
        this.userRepository = userRepository;
        this.announcementRepository = announcementRepository;
        this.bidRepository = bidRepository;
        this.blockVisibility = blockVisibility;
        this.notificationDispatcher = notificationDispatcher;
        this.auditService = auditService;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.properties = properties;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    @Scheduled(cron = "${yadony.ratings.reminders.cron:0 20 * * * *}", zone = "UTC")
    public void run() {
        if (!properties.enabled()) {
            return;
        }
        Instant instant = clock.instant();
        LocalDateTime now = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        LocalDateTime deliveredBefore = now.minus(properties.delays().get(0));
        short max = (short) properties.delays().size();
        UUID after = FIRST;
        int sent = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<UUID> raters = requestRepository.findRaterIdsToRemind(now, deliveredBefore, max, after,
                    PageRequest.of(0, batchSize));
            for (UUID raterId : raters) {
                if (remind(raterId, instant, now)) {
                    sent++;
                }
            }
            if (raters.size() < batchSize) {
                break;
            }
            after = raters.get(raters.size() - 1);
        }
        if (sent > 0) {
            log.info("Rappels d'avis envoyés : {}", sent);
        }
    }

    private boolean remind(UUID raterId, Instant instant, LocalDateTime now) {
        try {
            Reminder reminder = tx.execute(status -> reserve(raterId, instant, now));
            if (reminder == null) {
                return false;
            }
            send(raterId, reminder, now);
            return true;
        } catch (RuntimeException e) {
            log.warn("Rappel d'avis en échec, raterId={}", raterId, e);
            return false;
        }
    }

    /** Réserve les rappels dus de ce noteur (compteur + horodatage) ; null s'il n'y a rien à lui envoyer. */
    private Reminder reserve(UUID raterId, Instant instant, LocalDateTime now) {
        UserEntity rater = userRepository.findById(raterId).orElse(null);
        if (rater == null || rater.getDeletedAt() != null || rater.getStatus() != UserStatus.ACTIVE
                || !UserZones.isWithinWindow(rater.getCountry(), instant,
                        properties.windowStartHour(), properties.windowEndHour())
                || requestRepository.existsByRaterIdAndLastReminderAtAfter(raterId, now.minus(QUIET_PERIOD))) {
            return null;
        }
        Set<UUID> hidden = blockVisibility.hiddenUserIdsFor(raterId);
        // La plus ancienne livraison d'abord : c'est elle que le texte nomme en premier.
        List<RatingRequestEntity> visible = requestRepository.findPendingForRater(raterId, now).stream()
                .filter(r -> !hidden.contains(r.getRatedUserId()))
                .toList();
        // Il faut une demande due maintenant pour envoyer ; celles des 24 h à venir l'accompagnent.
        if (visible.stream().noneMatch(r -> isDue(r, now))) {
            return null;
        }
        LocalDateTime horizon = now.plus(GROUPING_HORIZON);
        List<Reserved> reserved = visible.stream()
                .filter(r -> isDue(r, horizon))
                .map(r -> reserveOne(r, now))
                .filter(r -> r != null)
                .toList();
        if (reserved.isEmpty()) {
            return null;
        }
        return new Reminder(
                reserved.stream().map(Reserved::request).toList(),
                reserved.stream().map(Reserved::ratedUser)
                        .map(RatingReminderScheduler::firstName)
                        .toList());
    }

    private Reserved reserveOne(RatingRequestEntity r, LocalDateTime now) {
        UserEntity rated = userRepository.findById(r.getRatedUserId())
                .filter(u -> u.getDeletedAt() == null)
                .orElse(null);
        if (rated == null || !announcementRepository.existsById(r.getAnnouncementId())
                || bidRepository.findAllById(r.getBidIds()).isEmpty()) {
            return null;
        }
        short current = r.getReminderCount();
        int updated = requestRepository.reserveReminder(r.getId(), current, (short) (current + 1), now,
                now.plus(GROUPING_HORIZON).minus(properties.delays().get(current)));
        return updated == 1 ? new Reserved(r, rated) : null;
    }

    private boolean isDue(RatingRequestEntity r, LocalDateTime at) {
        int count = r.getReminderCount();
        List<Duration> delays = properties.delays();
        if (r.isOnHold() || count >= delays.size() || r.getLastDeliveredAt().plus(delays.get(count)).isAfter(at)) {
            return false;
        }
        return count == 0 || r.getLastReminderAt() == null
                || !r.getLastReminderAt().plus(delays.get(count).minus(delays.get(count - 1))).isAfter(at);
    }

    private void send(UUID raterId, Reminder reminder, LocalDateTime now) {
        List<RatingRequestEntity> requests = reminder.requests();
        var messages = notificationDispatcher.messagesFor(raterId);
        NotificationText text;
        if (requests.size() == 1) {
            text = NotificationTexts.ratingReminder(messages, reminder.names().get(0),
                    daysLeft(requests.get(0).getExpiresAt(), now));
        } else {
            text = NotificationTexts.ratingReminderGrouped(messages, requests.size(), reminder.distinctNames());
        }
        notificationDispatcher.notifyUser(raterId, text.title(), text.body(), Map.of(
                "type", NOTIFICATION_TYPE, "count", String.valueOf(requests.size())));
        auditService.log("USER", raterId, "RATING_REMINDER_SENT", raterId, Map.of(
                "requestIds", requests.stream().map(r -> r.getId().toString()).toList()));
    }

    /** Jours restants avant l'échéance, arrondis au supérieur, au moins 1. */
    private static long daysLeft(LocalDateTime expiresAt, LocalDateTime now) {
        long seconds = Duration.between(now, expiresAt).getSeconds();
        return Math.max(1, Math.ceilDiv(seconds, Duration.ofDays(1).getSeconds()));
    }

    private static String firstName(UserEntity user) {
        String firstName = user.getFirstName();
        return firstName == null || firstName.isBlank() ? user.publicDisplayName() : firstName.trim();
    }

    private record Reserved(RatingRequestEntity request, UserEntity ratedUser) {}

    /** {@code names.get(i)} est le prénom de la personne notée par {@code requests.get(i)}. */
    private record Reminder(List<RatingRequestEntity> requests, List<String> names) {

        /** Une personne notée sur deux trajets n'est nommée qu'une fois. */
        List<String> distinctNames() {
            Map<UUID, String> people = new LinkedHashMap<>();
            for (int i = 0; i < requests.size(); i++) {
                people.putIfAbsent(requests.get(i).getRatedUserId(), names.get(i));
            }
            return List.copyOf(people.values());
        }
    }
}
