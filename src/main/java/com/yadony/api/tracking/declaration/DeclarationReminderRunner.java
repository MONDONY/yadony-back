package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.DepartureRules;
import com.yadony.api.matching.TripTimezones;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.NotificationText;
import com.yadony.api.notifications.NotificationTexts;
import com.yadony.api.notifications.NotificationTypes;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Travail de la tâche des relances (§ 5.7), une méthode par étape. Les méthodes « du lot »
 * ({@code askSendersDue}, {@code escalateUnconfirmedHandovers}, {@code autoConfirmDue},
 * {@code askTravelersDeliveryDue}, {@code remindDue}) cherchent les colis à traiter puis traitent CHAQUE colis dans sa
 * propre transaction ({@code REQUIRES_NEW}, modèle {@code HandoverDeadlineExpiryRunner}) : une erreur est journalisée
 * et le lot continue. Pas de {@code @Transactional} sur la classe : un appel interne ne passerait pas par le proxy,
 * d'où un {@link TransactionTemplate}.
 *
 * <p>Toute écriture se fait sous le verrou du colis, colis et déclaration relus. Les règles du litige et de la
 * livraison d'office restent dans {@link HandoverDeclarationService} (une seule ouverture de litige, un seul chemin
 * de versement). Cette classe ne fait rien drapeau éteint : c'est {@link DeclarationReminderScheduler} qui s'en
 * assure, et le service refuse aussi.
 */
@Component
public class DeclarationReminderRunner {

    private static final Logger log = LoggerFactory.getLogger(DeclarationReminderRunner.class);

    /**
     * Une déclaration retirée depuis plus longtemps que cela (le retrait date {@code respondedAt}) ne bloque plus une
     * nouvelle question : sans cela, un colis dont la déclaration a été retirée tomberait dans l'oubli.
     */
    static final Duration WITHDRAWN_COOLDOWN = Duration.ofHours(24);

    private final HandoverDeclarationRepository declarations;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final TrackingEventRepository trackingEvents;
    private final UserRepository userRepository;
    private final NotificationDispatcher notificationDispatcher;
    private final HandoverDeclarationService service;
    private final DeclarationProperties properties;
    private final TransactionTemplate newTransaction;

    public DeclarationReminderRunner(HandoverDeclarationRepository declarations,
                                     BidRepository bidRepository,
                                     AnnouncementRepository announcementRepository,
                                     TrackingEventRepository trackingEvents,
                                     UserRepository userRepository,
                                     NotificationDispatcher notificationDispatcher,
                                     HandoverDeclarationService service,
                                     DeclarationProperties properties,
                                     PlatformTransactionManager transactionManager) {
        this.declarations = declarations;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.trackingEvents = trackingEvents;
        this.userRepository = userRepository;
        this.notificationDispatcher = notificationDispatcher;
        this.service = service;
        this.properties = properties;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ── Lots ─────────────────────────────────────────────────────────────────

    /**
     * Première question à l'expéditeur : colis {@code ACCEPTED}, remise non scannée, aucune déclaration, trajet non
     * parti, {@code firstAskBeforeDeadline} (2 h) avant la date limite de dépôt. L'app l'affiche aussitôt ; sa
     * notification part à la date limite par la relance échue (07:00 si elle tombe dans la pause de nuit), ou dans ce
     * passage si la date limite est déjà atteinte.
     */
    public void askSendersDue(Instant now) {
        LocalDateTime nowUtc = utc(now);
        forEach("question à l'expéditeur",
                declarations.findHandoverAskCandidates(nowUtc.plus(properties.firstAskBeforeDeadline()),
                        nowUtc.minus(WITHDRAWN_COOLDOWN)),
                bidId -> askSender(bidId, now, nowUtc));
    }

    /** Remises non confirmées 24 h après le départ : litige {@code HANDOVER_UNCONFIRMED} pour l'admin. */
    public void escalateUnconfirmedHandovers(Instant now) {
        // Marge d'un jour sur les fuseaux ; l'instant exact est revérifié sous verrou par le service.
        LocalDate latestDeparture = LocalDate.ofInstant(now.minus(properties.unconfirmedHandoverAfterDeparture()),
                ZoneOffset.UTC).plusDays(1);
        forEach("litige de remise non confirmée", declarations.findHandoverEscalationCandidates(latestDeparture),
                bidId -> service.escalateUnconfirmedHandover(bidId, now));
    }

    /** Livraisons déclarées restées sans réponse à l'échéance : validées d'office ou litige (selon l'app de l'expéditeur). */
    public void autoConfirmDue(Instant now) {
        List<UUID> due = declarations.findDueAutoConfirm(utc(now)).stream().map(HandoverDeclarationEntity::getId).toList();
        forEach("validation de livraison à 48 h", due, id -> service.autoConfirmOrEscalate(id, now));
    }

    /** Question « Avez-vous livré ? » au voyageur dont le jour d'arrivée est passé, envoyée dans le même passage. */
    public void askTravelersDeliveryDue(Instant now) {
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        forEach("question au voyageur",
                declarations.findDeliveryAskCandidates(today, utc(now).minus(WITHDRAWN_COOLDOWN)), bidId -> {
            try {
                service.askTraveler(bidId, now).ifPresent(d -> sendFirstQuestion(d, now));
            } catch (YadonyBusinessException e) {
                log.debug("Question de livraison du colis {} sautée : {}", bidId, e.getErrorCode());
            }
        });
    }

    /** Relances échues. */
    public void remindDue(Instant now) {
        List<UUID> due = declarations.findDueReminders(utc(now)).stream().map(HandoverDeclarationEntity::getId).toList();
        forEach("relance", due, id -> remind(id, now));
    }

    // ── Un colis ─────────────────────────────────────────────────────────────

    private void askSender(UUID bidId, Instant now, LocalDateTime nowUtc) {
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null || bid.getHandoverDeadline() == null
                || bid.getHandoverDeadline().minus(properties.firstAskBeforeDeadline()).isAfter(nowUtc)
                || trackingEvents.existsByBidIdAndEventType(bidId, TrackingEventType.DEPART)) {
            return;
        }
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (announcement == null || DepartureRules.hasDeparted(announcement, now)) {
            return;
        }
        try {
            sendFirstQuestion(service.askSender(bidId), now);
        } catch (YadonyBusinessException e) {
            // Colis plus accepté, signalement d'absence ouvert : rien à demander.
            log.debug("Question de remise du colis {} sautée : {}", bidId, e.getErrorCode());
        }
    }

    /**
     * Une relance, si elle est échue : notification à la partie qui doit répondre, {@code reminderCount++}, prochaine
     * relance selon le rythme (§ 5.7) ; pour une livraison déclarée, seulement aux échéances {@code deliveryReminders}
     * (24 h, 44 h), puis plus rien. La première notification et ses rappels tous partis, rien n'est plus envoyé : la
     * question reste posée dans l'app et la relance s'arrête ({@link HandoverDeclarationService#stopReminders}).
     * Colis relu sous verrou : s'il n'est plus dans un statut où la déclaration a un
     * sens (annulé, déjà remis ou livré…), la déclaration est close sans rien envoyer. À appeler dans une transaction
     * ({@link #remindDue} s'en charge).
     */
    public void remind(UUID declarationId, Instant now) {
        UUID bidId = declarations.findBidIdById(declarationId).orElse(null);
        if (bidId == null) {
            return;
        }
        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = declarations.findById(declarationId).orElse(null);
        LocalDateTime nowUtc = utc(now);
        if (d == null || !DeclarationStatus.OPEN.contains(d.getStatus()) || d.getNextReminderAt() == null
                || d.getNextReminderAt().isAfter(nowUtc)) {
            return;
        }
        if (d.getStatus() == DeclarationStatus.DENIED) {
            // Un démenti attend une décision, pas une relance.
            d.setNextReminderAt(null);
            declarations.save(d);
            return;
        }
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        AnnouncementEntity announcement = bid == null ? null
                : announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (bid == null || announcement == null || !stillMakesSense(d, bid)) {
            service.closeObsolete(d);
            return;
        }
        if (!isDeclaredDelivery(d) && ReminderSchedule.exhausted(d.getReminderCount(), d.getStage(), properties)) {
            service.stopReminders(d, bid.getSenderId(), announcement.getTravelerId());
            return;
        }

        sendAndSchedule(d, bid, announcement, nowUtc);
    }

    /**
     * Première notification d'une question qui vient d'être posée ({@code ASKED}, aucune relance partie) : elle part
     * tout de suite, sauf dans la pause de nuit, où la relance échue de 07:00 la portera, et sauf si elle est planifiée
     * plus tard (question à l'expéditeur avant la date limite de dépôt).
     */
    private void sendFirstQuestion(HandoverDeclarationEntity d, Instant now) {
        if (d == null || d.getStatus() != DeclarationStatus.ASKED || d.getReminderCount() != 0) {
            return;
        }
        BidEntity bid = bidRepository.findById(d.getBidId()).orElse(null);
        AnnouncementEntity announcement = bid == null ? null
                : announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (announcement == null) {
            return;
        }
        LocalDateTime nowUtc = utc(now);
        if (d.getNextReminderAt() != null && d.getNextReminderAt().isAfter(nowUtc)) {
            return;
        }
        ZoneId zone = d.getStage() == DeclarationStage.HANDOVER
                ? TripTimezones.zoneOf(announcement.getTimezone()) : service.deliveryZoneOf(announcement);
        if (!ReminderSchedule.outOfQuietHours(nowUtc, zone, properties.quietStart(), properties.quietEnd())
                .equals(nowUtc)) {
            return;
        }
        sendAndSchedule(d, bid, announcement, nowUtc);
    }

    /**
     * Envoie, compte la relance partie ({@code reminderCount++}) et planifie la suivante. Une question reposée met fin
     * au report d'un « Pas encore » ({@code respondedAt} effacé) : la fenêtre de l'app peut revenir.
     */
    private void sendAndSchedule(HandoverDeclarationEntity d, BidEntity bid, AnnouncementEntity announcement,
                                 LocalDateTime nowUtc) {
        send(d, bid, announcement);
        if (d.getStatus() == DeclarationStatus.ASKED) {
            d.setRespondedAt(null);
        }
        d.setReminderCount(d.getReminderCount() + 1);
        d.setNextReminderAt(nextReminder(d, announcement, nowUtc));
        declarations.save(d);
    }

    /** « J'ai livré » : la notification part à la déclaration, la tâche n'envoie que les rappels à 24 h et 44 h. */
    private static boolean isDeclaredDelivery(HandoverDeclarationEntity d) {
        return d.getStage() == DeclarationStage.DELIVERY && d.getStatus() == DeclarationStatus.PENDING;
    }

    private static boolean stillMakesSense(HandoverDeclarationEntity d, BidEntity bid) {
        return d.getStage() == DeclarationStage.HANDOVER
                ? bid.getStatus() == BidStatus.ACCEPTED
                : BidStatus.EN_ROUTE.contains(bid.getStatus());
    }

    /**
     * Prochaine relance, {@code reminderCount} déjà incrémenté pour la notification qui vient de partir (la question
     * compte pour la première).
     */
    private LocalDateTime nextReminder(HandoverDeclarationEntity d, AnnouncementEntity announcement,
                                       LocalDateTime nowUtc) {
        ZoneId zone = d.getStage() == DeclarationStage.HANDOVER
                ? TripTimezones.zoneOf(announcement.getTimezone()) : service.deliveryZoneOf(announcement);
        if (!isDeclaredDelivery(d)) {
            return ReminderSchedule.afterSent(nowUtc, d.getReminderCount(), d.getStage(), properties, zone);
        }
        // Livraison déclarée : rappels à l'expéditeur aux échéances fixes depuis la déclaration, puis plus rien.
        List<Duration> schedule = properties.deliveryReminders();
        if (d.getReminderCount() >= schedule.size()) {
            return null;
        }
        LocalDateTime from = d.getDeclaredAt() != null ? d.getDeclaredAt() : nowUtc;
        return ReminderSchedule.outOfQuietHours(from.plus(schedule.get(d.getReminderCount())), zone,
                properties.quietStart(), properties.quietEnd());
    }

    private void send(HandoverDeclarationEntity d, BidEntity bid, AnnouncementEntity announcement) {
        UUID senderId = bid.getSenderId();
        UUID travelerId = announcement.getTravelerId();
        UUID recipient;
        NotificationText text;
        if (d.getStage() == DeclarationStage.HANDOVER) {
            if (d.getStatus() == DeclarationStatus.ASKED) {
                recipient = senderId;
                text = NotificationTexts.handoverQuestion(messagesFor(recipient), firstName(travelerId));
            } else {
                recipient = travelerId;
                text = NotificationTexts.handoverDeclared(messagesFor(recipient), firstName(senderId));
            }
        } else if (d.getStatus() == DeclarationStatus.ASKED) {
            recipient = travelerId;
            text = NotificationTexts.deliveryQuestion(messagesFor(recipient), firstName(senderId));
        } else {
            recipient = senderId;
            text = NotificationTexts.deliveryDeclared(messagesFor(recipient), firstName(travelerId));
        }
        Map<String, String> data = new HashMap<>();
        data.put("type", HandoverDeclarationService.NOTIFICATION_TYPE);
        data.put("bidId", bid.getId().toString());
        if (d.getReminderCount() > 0 || isDeclaredDelivery(d)) {
            // Rappel : push seulement, l'e-mail est parti avec la première notification (NotificationEmailPolicy).
            data.put(NotificationTypes.REMINDER_FLAG, "true");
        }
        notificationDispatcher.notifyUser(recipient, text.title(), text.body(), Map.copyOf(data));
    }

    private Messages messagesFor(UUID userId) {
        return notificationDispatcher.messagesFor(userId);
    }

    private String firstName(UUID userId) {
        return userRepository.findById(userId).map(UserEntity::getFirstName).orElse(null);
    }

    // ── Interne ──────────────────────────────────────────────────────────────

    /** Chaque identifiant dans sa propre transaction ; une erreur est journalisée, le lot continue. */
    private void forEach(String what, List<UUID> ids, Consumer<UUID> action) {
        for (UUID id : ids) {
            try {
                newTransaction.executeWithoutResult(status -> action.accept(id));
            } catch (RuntimeException e) {
                log.error("Tâche des relances, {} de {} échouée : {}", what, id, e.toString());
            }
        }
    }

    private static LocalDateTime utc(Instant now) {
        return LocalDateTime.ofInstant(now, ZoneOffset.UTC);
    }
}
