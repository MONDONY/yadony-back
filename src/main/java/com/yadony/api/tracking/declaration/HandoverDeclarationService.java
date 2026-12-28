package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.DepartureRules;
import com.yadony.api.matching.TripTimezones;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.notifications.NotificationText;
import com.yadony.api.notifications.NotificationTexts;
import com.yadony.api.tracking.AbsenceReportLookup;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import com.yadony.api.tracking.declaration.events.DeclarationChangedEvent;
import com.yadony.api.tracking.declaration.events.DeclarationDisputeWithdrawnEvent;
import com.yadony.api.tracking.declaration.events.DeliveryQuestionUnansweredEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Déclarations de remise (§ 5.1) : l'expéditeur dit avoir donné son colis, le voyageur confirme (mêmes effets
 * qu'un scan DEPART, via {@link ParcelTransitions}) ou dément (litige {@code HANDOVER_DENIED}). Déclarations de
 * livraison (§ 5.2) : le voyageur dit avoir livré, l'expéditeur confirme (mêmes effets que le code de retrait),
 * dément (le voyageur conteste ou retire) ou se tait (validation ou litige à 48 h). Ne dépend jamais
 * de {@code TrackingService} : c'est lui qui appelle {@link #supersedeIfOpen} après un scan ou un code.
 *
 * <p>Toute écriture se fait sous le verrou du colis ({@code bidRepository.lockForUpdate}), propriété vérifiée
 * avant le verrou par projections scalaires, puis colis et déclaration relus.
 */
@Service
@Transactional
public class HandoverDeclarationService {

    static final String NOTIFICATION_TYPE = "HANDOVER_CONFIRMATION_PENDING";
    private static final String AUDIT_ENTITY = "HANDOVER_DECLARATION";

    private final HandoverDeclarationRepository declarations;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final ParcelTransitions parcelTransitions;
    private final TrackingEventRepository trackingEvents;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final NotificationDispatcher notificationDispatcher;
    private final DeclarationProperties properties;
    private final List<AbsenceReportLookup> absenceReportLookups;
    private final List<DeclarationDisputeLookup> disputeLookups;
    private final Clock clock;

    @Autowired
    public HandoverDeclarationService(HandoverDeclarationRepository declarations,
                                      BidRepository bidRepository,
                                      AnnouncementRepository announcementRepository,
                                      UserRepository userRepository,
                                      ParcelTransitions parcelTransitions,
                                      TrackingEventRepository trackingEvents,
                                      AuditService auditService,
                                      ApplicationEventPublisher eventPublisher,
                                      NotificationDispatcher notificationDispatcher,
                                      DeclarationProperties properties,
                                      List<AbsenceReportLookup> absenceReportLookups,
                                      List<DeclarationDisputeLookup> disputeLookups) {
        this(declarations, bidRepository, announcementRepository, userRepository, parcelTransitions, trackingEvents,
                auditService, eventPublisher, notificationDispatcher, properties, absenceReportLookups, disputeLookups,
                Clock.systemUTC());
    }

    HandoverDeclarationService(HandoverDeclarationRepository declarations,
                               BidRepository bidRepository,
                               AnnouncementRepository announcementRepository,
                               UserRepository userRepository,
                               ParcelTransitions parcelTransitions,
                               TrackingEventRepository trackingEvents,
                               AuditService auditService,
                               ApplicationEventPublisher eventPublisher,
                               NotificationDispatcher notificationDispatcher,
                               DeclarationProperties properties,
                               List<AbsenceReportLookup> absenceReportLookups,
                               List<DeclarationDisputeLookup> disputeLookups,
                               Clock clock) {
        this.declarations = declarations;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.parcelTransitions = parcelTransitions;
        this.trackingEvents = trackingEvents;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.notificationDispatcher = notificationDispatcher;
        this.properties = properties;
        this.absenceReportLookups = List.copyOf(absenceReportLookups);
        this.disputeLookups = List.copyOf(disputeLookups);
        this.clock = clock;
    }

    // ── Expéditeur ───────────────────────────────────────────────────────────

    /**
     * Question « Avez-vous remis votre colis ? » posée par la tâche des relances : déclaration {@code ASKED}, visible
     * tout de suite dans l'app. Sa notification attend la date limite de dépôt (et la fin de la pause de nuit) : 2 h
     * avant, l'expéditeur reçoit déjà « Plus que 2 h pour déposer » ({@code HANDOVER_REMINDER_H2}). Une déclaration
     * déjà ouverte est rendue telle quelle.
     *
     * <p>{@code noRollbackFor} : la tâche des relances appelle cette méthode dans sa transaction {@code REQUIRES_NEW}
     * et attrape l'erreur métier attendue (colis plus accepté, signalement d'absence ouvert). Tous ces refus sont levés
     * AVANT la première écriture : sans cette exception, l'intercepteur marquait la transaction partagée
     * rollback-only et son commit levait {@code UnexpectedRollbackException}, journalisée en ERROR à chaque passage.
     */
    @Transactional(noRollbackFor = YadonyBusinessException.class)
    public HandoverDeclarationEntity askSender(UUID bidId) {
        requireEnabled();
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER);
        if (open.isPresent()) {
            return open.get();
        }
        requireAccepted(bid);
        requireNoAbsenceReport(bidId, DeclarationStage.HANDOVER);
        AnnouncementEntity announcement = loadAnnouncement(bid);

        HandoverDeclarationEntity d = newDeclaration(bid, DeclarationStage.HANDOVER, DeclarationParty.SENDER);
        d.setStatus(DeclarationStatus.ASKED);
        LocalDateTime notifyAt = now();
        if (bid.getHandoverDeadline() != null && bid.getHandoverDeadline().isAfter(notifyAt)) {
            notifyAt = bid.getHandoverDeadline();
        }
        d.setNextReminderAt(ReminderSchedule.outOfQuietHours(notifyAt, zoneOf(announcement),
                properties.quietStart(), properties.quietEnd()));
        d = declarations.save(d);
        audit(d, "HANDOVER_ASKED", null, Map.of());
        changed(d, null);
        return d;
    }

    /**
     * « J'ai donné mon colis », spontané ou en réponse à la question : déclaration {@code PENDING}, voyageur
     * prévenu tout de suite, puis relancé selon le rythme (§ 5.7). Idempotent : une déclaration déjà faite est rendue
     * telle quelle.
     */
    public HandoverDeclarationEntity declareHandedOver(UUID bidId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        BidRepository.BidParties parties = partiesOf(bidId);
        requireSender(parties, sender);

        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        ParcelTransitions.assertNotShoppingHandover(bid);
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER);
        if (open.isPresent() && open.get().getStatus() != DeclarationStatus.ASKED) {
            return open.get();
        }
        requireAccepted(bid);
        requireNoAbsenceReport(bidId, DeclarationStage.HANDOVER);
        AnnouncementEntity announcement = loadAnnouncement(bid);

        HandoverDeclarationEntity d = open.orElseGet(
                () -> newDeclaration(bid, DeclarationStage.HANDOVER, DeclarationParty.SENDER));
        LocalDateTime now = now();
        d.setStatus(DeclarationStatus.PENDING);
        d.setDeclarerId(sender.getId());
        d.setDeclaredAt(now);
        // Un « Pas encore » antérieur ne vaut pas réponse du voyageur.
        d.setRespondedAt(null);
        // La notification envoyée ci-dessous est la première : la tâche n'a plus que les rappels à envoyer.
        d.setReminderCount(1);
        d.setNextReminderAt(ReminderSchedule.afterSent(now, 1, DeclarationStage.HANDOVER, properties,
                zoneOf(announcement)));
        d = declarations.save(d);
        audit(d, "HANDOVER_DECLARED", sender.getId(), Map.of());
        changed(d, sender.getId());

        UUID travelerId = announcement.getTravelerId();
        NotificationText text = NotificationTexts.handoverDeclared(
                notificationDispatcher.messagesFor(travelerId), sender.getFirstName());
        notify(travelerId, text, bidId);
        return d;
    }

    /**
     * « Pas encore » : la question reste posée et repart avec tous ses rappels devant elle, puisque la personne répond
     * (§ 5.7). {@code respondedAt} note le report : la liste « à confirmer » rend alors {@code snoozedUntil} jusqu'à
     * cette relance.
     */
    public void answerNotYet(UUID declarationId, String firebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(firebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireSender(partiesOf(bidId), sender);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        BidEntity bid = loadBid(bidId);
        AnnouncementEntity announcement = loadAnnouncement(bid);
        LocalDateTime now = now();
        d.setRespondedAt(now);
        d.setReminderCount(1);
        d.setNextReminderAt(ReminderSchedule.afterSent(now, 1, DeclarationStage.HANDOVER, properties,
                zoneOf(announcement)));
        declarations.save(d);
        audit(d, "HANDOVER_NOT_YET", sender.getId(), Map.of());
        changed(d, sender.getId());
    }

    /**
     * « Je me suis trompé, je ne l'ai pas encore donné » après un démenti du voyageur : déclaration retirée,
     * litige {@code HANDOVER_DENIED} fermé, colis toujours {@code ACCEPTED}.
     */
    public void withdrawHandover(UUID declarationId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireSender(partiesOf(bidId), sender);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        d.setStatus(DeclarationStatus.WITHDRAWN);
        d.setRespondedAt(now());
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, "HANDOVER_WITHDRAWN", sender.getId(), Map.of());
        eventPublisher.publishEvent(new DeclarationDisputeWithdrawnEvent(bidId, DisputeTypes.HANDOVER_DENIED,
                sender.getId()));
        changed(d, sender.getId());
    }

    // ── Voyageur ─────────────────────────────────────────────────────────────

    /** « Reçu » : mêmes effets qu'un scan DEPART (méthode {@link ScanMethod#DECLARATION}), photo facultative. */
    public HandoverDeclarationEntity confirmHandover(UUID declarationId, String travelerFirebaseUid, String photoKey) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        markReceived(d, traveler, photoKey, "HANDOVER_CONFIRMED");
        return d;
    }

    /**
     * « J'ai tout reçu » : confirme d'un coup les déclarations de remise en attente d'un trajet, tout ou rien.
     * Une seule transaction, verrous des colis pris dans l'ordre croissant des identifiants (deux appels
     * concurrents ne s'interbloquent pas), et tout est contrôlé avant la première remise : propriété (avant
     * tout verrou), même trajet, déclarations encore en attente, colis encore {@code ACCEPTED}, sans signalement
     * d'absence ni blocage de remise. Une liste périmée refuse l'ensemble ({@code declaration-list-stale}) et le
     * voyageur recharge sa liste. Sans photo : elle s'ajoute après coup ({@link #attachPhoto}).
     */
    public List<HandoverDeclarationEntity> confirmAll(UUID announcementId, List<UUID> declarationIds,
                                                      String travelerFirebaseUid) {
        requireEnabled();
        if (declarationIds == null || declarationIds.isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "declaration-list-empty",
                    "problem.declaration-list-empty");
        }
        UserEntity traveler = currentUser(travelerFirebaseUid);
        List<UUID> ids = declarationIds.stream().distinct().toList();

        // Propriété par projections scalaires, avant le moindre verrou.
        TreeSet<UUID> bidIds = new TreeSet<>();
        for (UUID id : ids) {
            UUID bidId = bidIdOf(id);
            requireTraveler(partiesOf(bidId), traveler);
            bidIds.add(bidId);
        }
        bidIds.forEach(bidRepository::lockForUpdate);

        // Relues après les verrous : l'état vu est celui d'après toute réponse concurrente.
        Map<UUID, HandoverDeclarationEntity> byId = new HashMap<>();
        declarations.findByIdIn(ids).forEach(d -> byId.put(d.getId(), d));
        List<HandoverDeclarationEntity> ordered = new ArrayList<>();
        for (UUID id : ids) {
            HandoverDeclarationEntity d = byId.get(id);
            if (d == null) {
                throw listStale();
            }
            if (!announcementId.equals(d.getAnnouncementId())) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                        "problem.forbidden.declaration-traveler");
            }
            ordered.add(d);
        }
        ordered.sort(Comparator.comparing(HandoverDeclarationEntity::getBidId));

        Map<UUID, BidEntity> bids = new HashMap<>();
        for (HandoverDeclarationEntity d : ordered) {
            if (d.getStage() != DeclarationStage.HANDOVER || d.getStatus() != DeclarationStatus.PENDING) {
                throw listStale();
            }
            BidEntity bid = loadBid(d.getBidId());
            ParcelTransitions.assertNotShoppingHandover(bid);
            if (bid.getStatus() != BidStatus.ACCEPTED) {
                throw listStale();
            }
            requireReceivable(bid);
            bids.put(bid.getId(), bid);
        }

        // Tout est valide : les remises s'enchaînent, une exception annule l'ensemble de la transaction.
        for (HandoverDeclarationEntity d : ordered) {
            BidEntity bid = bids.get(d.getBidId());
            applyReceived(d, bid, loadAnnouncement(bid), traveler, null, "HANDOVER_CONFIRMED");
        }
        // Rendu dans l'ordre de la demande.
        return ids.stream().map(byId::get).toList();
    }

    /**
     * Photo ajoutée après coup sur une remise déjà confirmée : clé enregistrée sur la déclaration et posée sur
     * l'étape {@code DEPART} si celle-ci n'a pas de photo (une photo de scan n'est jamais écrasée).
     */
    public void attachPhoto(UUID declarationId, String photoKey, String firebaseUid) {
        requireEnabled();
        UserEntity traveler = currentUser(firebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.HANDOVER, DeclarationStatus.CONFIRMED);
        BidEntity bid = loadBid(bidId);
        String key = ParcelTransitions.validatedPhotoKey(bid, photoKey);
        if (key == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-url",
                    "problem.invalid-photo-url.l-url-de-la-photo-doit-etre-une");
        }

        d.setResponsePhotoKey(key);
        declarations.save(d);
        trackingEvents.findFirstByBidIdAndEventTypeOrderByScannedAtAsc(bidId, TrackingEventType.DEPART)
                .filter(e -> e.getPhotoUrl() == null || e.getPhotoUrl().isBlank())
                .ifPresent(e -> {
                    e.setPhotoUrl(key);
                    trackingEvents.save(e);
                });
        audit(d, "HANDOVER_PHOTO_ATTACHED", traveler.getId(), Map.of());
    }

    /** « Pas reçu » : déclaration {@code DENIED}, litige {@code HANDOVER_DENIED} ouvert, expéditeur prévenu. */
    public HandoverDeclarationEntity denyHandover(UUID declarationId, String travelerFirebaseUid) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        BidEntity bid = loadBid(bidId);
        requireAccepted(bid);

        d.setStatus(DeclarationStatus.DENIED);
        d.setRespondedAt(now());
        d.setNextReminderAt(null);
        d.setDisputeType(DisputeTypes.HANDOVER_DENIED);
        declarations.save(d);
        // Le litige lui-même est créé et journalisé par disputes/ après le commit.
        audit(d, "HANDOVER_DENIED", traveler.getId(), Map.of("disputeType", DisputeTypes.HANDOVER_DENIED));
        eventPublisher.publishEvent(new DisputeOpenedEvent(bidId, bid.getSenderId(), traveler.getId(),
                DisputeTypes.HANDOVER_DENIED));
        changed(d, traveler.getId());

        NotificationText text = NotificationTexts.handoverDenied(
                notificationDispatcher.messagesFor(bid.getSenderId()), traveler.getFirstName());
        notify(bid.getSenderId(), text, bidId);
        return d;
    }

    /**
     * « J'ai compris » sur l'avis d'un démenti de remise : l'expéditeur retire l'avis de sa liste
     * ({@code noticeAcknowledgedAt}), la déclaration et le litige ne changent pas. Réservé à l'expéditeur d'une
     * déclaration de remise {@code DENIED} ou {@code CONTESTED}. Idempotent : un avis déjà acquitté reste tel quel.
     */
    public void acknowledgeNotice(UUID declarationId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireSender(partiesOf(bidId), sender);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = declarations.findById(declarationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "declaration-not-found",
                        "problem.declaration-not-found"));
        boolean noticeStatus = d.getStatus() == DeclarationStatus.DENIED || d.getStatus() == DeclarationStatus.CONTESTED;
        if (d.getStage() != DeclarationStage.HANDOVER || !noticeStatus) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "declaration-not-open",
                    "problem.declaration-not-open");
        }
        if (d.getNoticeAcknowledgedAt() != null) {
            return;
        }
        d.setNoticeAcknowledgedAt(now());
        declarations.save(d);
        audit(d, "HANDOVER_NOTICE_ACKNOWLEDGED", sender.getId(), Map.of());
    }

    /**
     * Le voyageur corrige « Pas reçu » en « Reçu » tant que le litige n'est pas tranché : mêmes effets qu'une
     * confirmation, et le litige {@code HANDOVER_DENIED} est fermé.
     */
    public void correctToReceived(UUID declarationId, String travelerFirebaseUid, String photoKey) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        markReceived(d, traveler, photoKey, "HANDOVER_CORRECTED_TO_RECEIVED");
        eventPublisher.publishEvent(new DeclarationDisputeWithdrawnEvent(bidId, DisputeTypes.HANDOVER_DENIED,
                traveler.getId()));
    }

    // ── Livraison (§ 5.2) ────────────────────────────────────────────────────

    /**
     * « J'ai livré », spontané ou en réponse à la question : une fois le trajet parti, colis en route, sans
     * signalement d'absence du destinataire. Déclaration {@code PENDING}, validée d'office {@code autoConfirmAfter}
     * (48 h) pile après la déclaration (jamais décalée par la nuit) ; premier rappel à l'expéditeur au premier
     * {@code deliveryReminders} (24 h), hors pause de nuit dans le fuseau de la ville d'arrivée. Idempotent : une
     * déclaration déjà faite est rendue telle quelle.
     *
     * <p>Refusée (409 {@code delivery-dispute-decided}) quand l'admin a déjà tranché un litige de livraison de ce colis
     * (recette du 01/12, M-1) : sa décision fait foi, et une nouvelle déclaration suivie de 48 h de silence verserait
     * le voyageur contre l'avis que l'expéditeur avait donné. La livraison passe alors par le code de retrait, le
     * « Reçu » de l'expéditeur ou le support.
     */
    public HandoverDeclarationEntity declareDelivered(UUID bidId, String travelerFirebaseUid, String photoKey) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY);
        if (open.isPresent() && open.get().getStatus() != DeclarationStatus.ASKED) {
            return open.get();
        }
        requireDeliverable(bid);
        if (hasContested(bidId, DeclarationStage.DELIVERY)) {
            // Un litige de livraison est ouvert : l'admin tranche, une nouvelle déclaration ne doit pas pouvoir
            // être validée d'office à 48 h par-dessus.
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "delivery-dispute-open",
                    "problem.delivery-dispute-open");
        }
        if (deliveryDisputeDecided(bidId)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "delivery-dispute-decided",
                    "problem.delivery-dispute-decided");
        }
        AnnouncementEntity announcement = loadAnnouncement(bid);
        parcelTransitions.assertTripDeparted(bid, announcement, traveler);
        requireNoAbsenceReport(bidId, DeclarationStage.DELIVERY);
        String key = ParcelTransitions.validatedPhotoKey(bid, photoKey);

        HandoverDeclarationEntity d = open.orElseGet(
                () -> newDeclaration(bid, DeclarationStage.DELIVERY, DeclarationParty.TRAVELER));
        LocalDateTime now = now();
        d.setStatus(DeclarationStatus.PENDING);
        d.setDeclarerId(traveler.getId());
        d.setDeclaredAt(now);
        // Un « Pas encore » antérieur ne vaut pas réponse de l'expéditeur.
        d.setRespondedAt(null);
        d.setDeclarationPhotoKey(key);
        d.setAutoConfirmAt(now.plus(properties.autoConfirmAfter()));
        d.setReminderCount(0);
        d.setNextReminderAt(ReminderSchedule.outOfQuietHours(now.plus(properties.deliveryReminders().get(0)),
                deliveryZoneOf(announcement), properties.quietStart(), properties.quietEnd()));
        d = declarations.save(d);
        audit(d, "DELIVERY_DECLARED", traveler.getId(), Map.of("withPhoto", String.valueOf(key != null)));
        changed(d, traveler.getId());

        NotificationText text = NotificationTexts.deliveryDeclared(
                notificationDispatcher.messagesFor(bid.getSenderId()), traveler.getFirstName());
        notify(bid.getSenderId(), text, bidId);
        return d;
    }

    /**
     * « Pas encore » à la question « Avez-vous livré ? » : la question reste posée, relance suivante (§ 5.7), report
     * noté comme pour la remise ({@link #answerNotYet}).
     */
    public void answerDeliveryNotYet(UUID declarationId, String travelerFirebaseUid) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.DELIVERY, DeclarationStatus.ASKED);
        AnnouncementEntity announcement = loadAnnouncement(loadBid(bidId));
        LocalDateTime now = now();
        d.setRespondedAt(now);
        d.setReminderCount(1);
        d.setNextReminderAt(ReminderSchedule.afterSent(now, 1, DeclarationStage.DELIVERY, properties,
                deliveryZoneOf(announcement)));
        declarations.save(d);
        audit(d, "DELIVERY_NOT_YET", traveler.getId(), Map.of());
        changed(d, traveler.getId());
    }

    /**
     * « Reçu » de l'expéditeur : mêmes effets que le code de retrait ({@code COMPLETED}, étape {@code ARRIVEE},
     * {@code DeliveryConfirmedEvent}, versement du voyageur). Sous le verrou, la déclaration doit être encore
     * {@code PENDING} et le colis encore en route : un code saisi juste avant a clos la déclaration et passé le
     * colis {@code COMPLETED}, ce second chemin refuse alors (409) et ne livre jamais deux fois.
     */
    public HandoverDeclarationEntity confirmDelivery(UUID declarationId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        BidRepository.BidParties parties = partiesOf(bidId);
        requireSender(parties, sender);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        BidEntity bid = loadBid(bidId);
        requireDeliverable(bid);
        applyDelivered(d, bid, sender.getId(), DeclarationStatus.CONFIRMED, "DELIVERY_CONFIRMED_BY_SENDER");
        return d;
    }

    /**
     * L'expéditeur dit « Reçu » de lui-même, après le départ, avec ou sans déclaration du voyageur : mêmes effets
     * que le code. Une déclaration ouverte est confirmée ; sans elle, une déclaration faite et confirmée par
     * l'expéditeur garde la trace de la réception.
     */
    public HandoverDeclarationEntity senderReceived(UUID bidId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        requireSender(partiesOf(bidId), sender);

        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        requireDeliverable(bid);
        parcelTransitions.assertTripDeparted(bid, loadAnnouncement(bid), sender);

        HandoverDeclarationEntity d = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)
                .orElseGet(() -> {
                    HandoverDeclarationEntity own = newDeclaration(bid, DeclarationStage.DELIVERY,
                            DeclarationParty.SENDER);
                    own.setDeclarerId(sender.getId());
                    own.setDeclaredAt(now());
                    return own;
                });
        applyDelivered(d, bid, sender.getId(), DeclarationStatus.CONFIRMED, "DELIVERY_CONFIRMED_BY_SENDER");
        return d;
    }

    /**
     * « Pas reçu » : déclaration {@code DENIED}, le voyageur est prévenu (écran 8 : contester ou retirer). Pas
     * encore de litige : c'est la contestation du voyageur qui l'ouvre.
     */
    public void denyDelivery(UUID declarationId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        BidRepository.BidParties parties = partiesOf(bidId);
        requireSender(parties, sender);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        requireDeliverable(loadBid(bidId));

        d.setStatus(DeclarationStatus.DENIED);
        d.setRespondedAt(now());
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, "DELIVERY_DENIED", sender.getId(), Map.of());
        changed(d, sender.getId());

        UUID travelerId = parties.getTravelerId();
        NotificationText text = NotificationTexts.deliveryDenied(
                notificationDispatcher.messagesFor(travelerId), sender.getFirstName());
        notify(travelerId, text, bidId);
    }

    /** « Contester » après un « Pas reçu » : déclaration {@code CONTESTED}, litige {@code DELIVERY_DENIED_CONTESTED}. */
    public void contestDeliveryDenial(UUID declarationId, String travelerFirebaseUid) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.DELIVERY, DeclarationStatus.DENIED);
        BidEntity bid = loadBid(bidId);
        escalate(d, bid, traveler.getId(), "DELIVERY_DENIAL_CONTESTED", DisputeTypes.DELIVERY_DENIED_CONTESTED);
    }

    /** « Je ne l'ai pas livré » après un « Pas reçu » : déclaration retirée, colis inchangé (de nouveau à livrer). */
    public void withdrawDelivery(UUID declarationId, String travelerFirebaseUid) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStage.DELIVERY, DeclarationStatus.DENIED);
        d.setStatus(DeclarationStatus.WITHDRAWN);
        d.setRespondedAt(now());
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, "DELIVERY_WITHDRAWN", traveler.getId(), Map.of());
        changed(d, traveler.getId());
    }

    /**
     * Échéance d'une livraison déclarée restée sans réponse (tâche des relances). Si l'app de l'expéditeur a déjà
     * lu ses confirmations en attente ({@code users.pending_confirmations_seen_at}), elle savait afficher l'écran
     * 7 : livraison validée d'office ({@code AUTO_CONFIRMED}, mêmes effets que le code), à condition que la remise du
     * colis soit prouvée ({@code BidRepository#isHandoverProven}, espèces exceptées). Sinon (remise non prouvée, app jamais vue, litige
     * de livraison déjà ouvert, ou litige de livraison déjà tranché par l'admin sur ce colis : recette du 01/12, M-1),
     * litige {@code DELIVERY_UNCONFIRMED} (neuf, même si un litige de ce type a déjà été tranché) et aucun versement :
     * après une décision de l'admin, le silence de l'expéditeur ne vaut jamais accord. Un signalement
     * d'absence du destinataire ouvert pendant les 48 h prime (§ 5.5) : la déclaration est close sans litige ni
     * versement (audit {@code DELIVERY_AUTO_CONFIRM_SKIPPED_ABSENCE_REPORT}), le parcours d'absence décide de
     * l'argent ; un litige en plus bloquerait à vie le versement « colis non réclamé ». Idempotent : sous le verrou,
     * une déclaration qui n'est plus en attente ou pas encore échue est laissée telle quelle ; un colis sorti du
     * parcours de livraison (livré par code, annulé…) clôt la déclaration sans rien verser. Sans effet drapeau éteint.
     */
    public void autoConfirmOrEscalate(UUID declarationId, Instant now) {
        if (!properties.enabled()) {
            return;
        }
        Optional<UUID> bidId = declarations.findBidIdById(declarationId);
        if (bidId.isEmpty()) {
            return;
        }
        bidRepository.lockForUpdate(bidId.get());
        HandoverDeclarationEntity d = declarations.findById(declarationId).orElse(null);
        if (d == null || d.getStage() != DeclarationStage.DELIVERY || d.getStatus() != DeclarationStatus.PENDING
                || d.getAutoConfirmAt() == null
                || d.getAutoConfirmAt().isAfter(LocalDateTime.ofInstant(now, ZoneOffset.UTC))) {
            return;
        }
        BidEntity bid = loadBid(d.getBidId());
        if (!BidStatus.EN_ROUTE.contains(bid.getStatus())) {
            // Seule cette déclaration est close : un litige d'une autre déclaration reste à l'admin.
            supersede(d);
            return;
        }
        if (hasAbsenceReport(bid.getId(), DeclarationStage.DELIVERY)) {
            // Signalement d'absence du destinataire ouvert pendant les 48 h : ni versement d'office ni litige, le
            // parcours d'absence (nouveau rendez-vous, garde puis « non réclamé », arbitrage) décide.
            supersede(d, "DELIVERY_AUTO_CONFIRM_SKIPPED_ABSENCE_REPORT");
            return;
        }
        boolean senderAppSeen = userRepository.findById(bid.getSenderId())
                .map(UserEntity::getPendingConfirmationsSeenAt).isPresent();
        // Litige de livraison ouvert pendant les 48 h : jamais de versement d'office, l'admin tranche.
        boolean contested = hasContested(bid.getId(), DeclarationStage.DELIVERY);
        // Litige de livraison déjà tranché par l'admin : le versement ne se décide plus sur un silence.
        boolean decided = deliveryDisputeDecided(bid.getId());
        // Remise attestée par le seul voyageur (DEPART scanné ou saisi, numéro de suivi public) : son « J'ai livré »
        // suivi du silence de l'expéditeur ne prouve pas qu'il a eu le colis. Pas de versement d'office, l'admin
        // tranche. Même règle que le versement « colis non réclamé » (UnclaimedParcelScheduler). Espèces : aucun
        // séquestre à protéger.
        boolean handoverProven = bid.getPaymentMethod() == PaymentMethod.CASH
                || bidRepository.isHandoverProven(bid.getId());
        if (senderAppSeen && !contested && !decided && handoverProven) {
            applyDelivered(d, bid, null, DeclarationStatus.AUTO_CONFIRMED, "DELIVERY_AUTO_CONFIRMED");
        } else {
            escalate(d, bid, null, "DELIVERY_UNCONFIRMED", DisputeTypes.DELIVERY_UNCONFIRMED);
        }
    }

    // ── Tâche des relances ───────────────────────────────────────────────────

    /**
     * Question « Avez-vous livré ? » posée au voyageur par la tâche des relances, une fois la journée d'arrivée
     * passée (fin de journée dans le fuseau de la ville d'arrivée) : déclaration {@code DELIVERY} {@code ASKED}
     * relancée tout de suite (hors pause de nuit). Vide quand la journée d'arrivée n'est pas finie, qu'un litige
     * de livraison est déjà ouvert ou qu'un litige de livraison a déjà été tranché par l'admin (le « oui » serait
     * refusé, {@code delivery-dispute-decided}) ; une déclaration déjà ouverte est rendue telle quelle. Colis hors
     * parcours de livraison ou signalement d'absence du destinataire ouvert : 4xx, que la tâche ignore ;
     * {@code noRollbackFor} pour la même raison que {@link #askSender} (refus levés avant toute écriture).
     */
    @Transactional(noRollbackFor = YadonyBusinessException.class)
    public Optional<HandoverDeclarationEntity> askTraveler(UUID bidId, Instant now) {
        requireEnabled();
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY);
        if (open.isPresent()) {
            return open;
        }
        requireDeliverable(bid);
        AnnouncementEntity announcement = loadAnnouncement(bid);
        ZoneId zone = deliveryZoneOf(announcement);
        if (!arrivalDayOver(announcement, zone, now) || hasContested(bidId, DeclarationStage.DELIVERY)
                || deliveryDisputeDecided(bidId)) {
            return Optional.empty();
        }
        requireNoAbsenceReport(bidId, DeclarationStage.DELIVERY);

        HandoverDeclarationEntity d = newDeclaration(bid, DeclarationStage.DELIVERY, DeclarationParty.TRAVELER);
        d.setStatus(DeclarationStatus.ASKED);
        d.setNextReminderAt(ReminderSchedule.outOfQuietHours(now(), zone, properties.quietStart(),
                properties.quietEnd()));
        d = declarations.save(d);
        audit(d, "DELIVERY_ASKED", null, Map.of());
        changed(d, null);
        return Optional.of(d);
    }

    /**
     * Remise non confirmée {@code unconfirmedHandoverAfterDeparture} (24 h) après le départ du trajet : litige
     * {@code HANDOVER_UNCONFIRMED} pour l'admin, jamais d'annulation automatique (espèces comprises). La déclaration
     * ouverte ({@code ASKED} ou {@code PENDING}) passe {@code CONTESTED}, avec le type du litige pour qu'un scan
     * ultérieur le retire ; sans déclaration, une déclaration {@code CONTESTED} est créée pour suivre le litige.
     * Idempotent : rien si le colis n'est plus {@code ACCEPTED}, si la remise est scannée, si le trajet n'est pas
     * parti depuis assez longtemps, si un signalement d'absence est ouvert (le chemin d'absence tranche), si un litige
     * de remise existe déjà, si le voyageur a déjà démenti ({@code HANDOVER_DENIED}) ou si l'admin a déjà tranché un
     * litige {@code HANDOVER_UNCONFIRMED} de ce colis (ouvert une seule fois : depuis V408 la base ne l'empêche plus,
     * et chaque « Classer sans suite » en rouvrirait un neuf au passage suivant). Sans effet drapeau éteint.
     */
    public void escalateUnconfirmedHandover(UUID bidId, Instant now) {
        if (!properties.enabled()) {
            return;
        }
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.ACCEPTED
                || trackingEvents.existsByBidIdAndEventType(bidId, TrackingEventType.DEPART)) {
            return;
        }
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (announcement == null
                || !DepartureRules.hasDeparted(announcement, now.minus(properties.unconfirmedHandoverAfterDeparture()))
                || hasAbsenceReport(bidId, DeclarationStage.HANDOVER)
                || hasContested(bidId, DeclarationStage.HANDOVER)
                || adminDecided(bidId, List.of(DisputeTypes.HANDOVER_UNCONFIRMED))) {
            return;
        }
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER);
        if (open.isPresent() && open.get().getStatus() == DeclarationStatus.DENIED) {
            return;
        }
        HandoverDeclarationEntity d = open.orElseGet(
                () -> newDeclaration(bid, DeclarationStage.HANDOVER, DeclarationParty.SENDER));
        escalate(d, bid, null, "HANDOVER_UNCONFIRMED_ESCALATED", DisputeTypes.HANDOVER_UNCONFIRMED);
    }

    /**
     * Décision de l'admin sur le colis d'un litige : la déclaration ouverte de l'étape et ses déclarations
     * {@code CONTESTED} passent {@code status} ({@code CONFIRMED} quand l'étape est actée, {@code SUPERSEDED} quand le
     * colis n'a jamais été remis). Aucun {@link DeclarationDisputeWithdrawnEvent} : le litige n'est pas retiré, l'admin
     * le résout dans la même transaction. Appelé sous le verrou du colis tenu par l'appelant ; actif drapeau éteint.
     */
    public void closeByAdminDecision(UUID bidId, DeclarationStage stage, DeclarationStatus status, UUID adminId) {
        List<HandoverDeclarationEntity> toClose = new ArrayList<>();
        declarations.findOpenByBidIdAndStage(bidId, stage).ifPresent(toClose::add);
        toClose.addAll(declarations.findByBidIdAndStageAndStatus(bidId, stage, DeclarationStatus.CONTESTED));
        for (HandoverDeclarationEntity d : toClose) {
            DeclarationStatus previous = d.getStatus();
            d.setStatus(status);
            d.setNextReminderAt(null);
            if (status == DeclarationStatus.CONFIRMED) {
                d.setRespondedAt(now());
            }
            declarations.save(d);
            audit(d, "DECLARATION_DECIDED_BY_ADMIN", adminId, Map.of("previousStatus", previous.name()));
            // L'admin n'est pas une partie du colis : changement « système » pour la conversation.
            changed(d, null);
        }
    }

    /**
     * Litige de déclaration tranché par l'admin sans décision sur le colis ({@code /resolve}, fonds de garantie) : les
     * déclarations {@code CONTESTED} ou {@code DENIED} du colis qui l'avaient ouvert ({@code disputeType} égal au type
     * du litige) passent {@code SUPERSEDED}. Sinon une livraison resterait refusée à vie
     * ({@code delivery-dispute-open}) et l'avis de démenti de remise resterait affiché. Aucun
     * {@link DeclarationDisputeWithdrawnEvent} : le litige est déjà résolu. Verrou du colis pris ici (appel depuis un
     * écouteur après commit) ; actif drapeau éteint (un litige ouvert drapeau allumé se tranche toujours).
     */
    public void closeAfterDisputeResolved(UUID bidId, String disputeType, UUID disputeId) {
        bidRepository.lockForUpdate(bidId);
        List<HandoverDeclarationEntity> toClose = declarations.findByBidIdAndDisputeTypeAndStatusIn(bidId, disputeType,
                List.of(DeclarationStatus.CONTESTED, DeclarationStatus.DENIED));
        for (HandoverDeclarationEntity d : toClose) {
            DeclarationStatus previous = d.getStatus();
            d.setStatus(DeclarationStatus.SUPERSEDED);
            d.setNextReminderAt(null);
            declarations.save(d);
            audit(d, "DECLARATION_CLOSED_BY_DISPUTE_RESOLUTION", null, Map.of("previousStatus", previous.name(),
                    "disputeType", disputeType, "disputeId", String.valueOf(disputeId)));
            changed(d, null);
        }
    }

    /** Déclaration que la tâche des relances trouve sans objet (colis annulé, etc.) : close sans litige ni message. */
    public void closeObsolete(HandoverDeclarationEntity d) {
        supersede(d);
    }

    /**
     * Première notification et rappels tous partis, délai de réponse passé : plus aucune relance. La déclaration garde
     * son statut, l'app montre toujours la question. Livraison sans réponse : l'équipe est prévenue
     * ({@link DeliveryQuestionUnansweredEvent}). Remise : rien de plus ici, le litige {@code HANDOVER_UNCONFIRMED}
     * s'ouvre 24 h après le départ ({@link #escalateUnconfirmedHandover}). À appeler sous le verrou du colis.
     */
    public void stopReminders(HandoverDeclarationEntity d, UUID senderId, UUID travelerId) {
        int sent = d.getReminderCount();
        d.setNextReminderAt(null);
        declarations.save(d);
        if (d.getStage() == DeclarationStage.DELIVERY) {
            audit(d, "DELIVERY_QUESTION_UNANSWERED", null, Map.of("notificationsSent", sent));
            eventPublisher.publishEvent(new DeliveryQuestionUnansweredEvent(d.getBidId(), senderId, travelerId));
        }
    }

    /** Dernier jour d'arrivée : date d'arrivée max (bateau), sinon d'arrivée, sinon celle du départ. */
    private static boolean arrivalDayOver(AnnouncementEntity announcement, ZoneId zone, Instant now) {
        LocalDate day = announcement.getArrivalDateMax() != null ? announcement.getArrivalDateMax()
                : announcement.getArrivalDate() != null ? announcement.getArrivalDate()
                : announcement.getDepartureDate();
        return day != null && !day.plusDays(1).atStartOfDay(zone).toInstant().isAfter(now);
    }

    // ── Scan ou code arrivé entre-temps ──────────────────────────────────────

    /**
     * Un scan DEPART ou un code de retrait vient d'enregistrer l'étape : la déclaration ouverte de cette étape
     * n'a plus d'objet ({@code SUPERSEDED}) ; démentie, son litige est retiré
     * ({@link DeclarationDisputeWithdrawnEvent}). Une déclaration déjà {@code CONTESTED} (litige ouvert par une
     * contestation ou une escalade) est close de même et son litige retiré : le code du destinataire est la
     * preuve. Appelé sous le verrou du colis tenu par l'appelant ; actif même drapeau éteint (une déclaration
     * faite avant l'extinction se clôt quand même).
     */
    public void supersedeIfOpen(UUID bidId, DeclarationStage stage) {
        declarations.findOpenByBidIdAndStage(bidId, stage).ifPresent(this::supersede);
        closeContested(bidId, stage);
    }

    /** Déclarations {@code CONTESTED} de l'étape closes par la preuve qui vient d'arriver, litiges retirés. */
    private void closeContested(UUID bidId, DeclarationStage stage) {
        declarations.findByBidIdAndStageAndStatus(bidId, stage, DeclarationStatus.CONTESTED)
                .forEach(this::supersede);
    }

    private boolean hasContested(UUID bidId, DeclarationStage stage) {
        return !declarations.findByBidIdAndStageAndStatus(bidId, stage, DeclarationStatus.CONTESTED).isEmpty();
    }

    /** L'admin a déjà tranché un litige de livraison issu d'une déclaration sur ce colis (M-1). */
    private boolean deliveryDisputeDecided(UUID bidId) {
        return adminDecided(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES);
    }

    private boolean adminDecided(UUID bidId, Collection<String> types) {
        return disputeLookups.stream().anyMatch(l -> l.hasAdminDecidedDispute(bidId, types));
    }

    /**
     * Déclaration close par la preuve qui vient d'arriver ; le litige qu'elle avait ouvert (type enregistré à
     * l'ouverture, {@code disputeType}), s'il existe, est retiré.
     */
    private void supersede(HandoverDeclarationEntity d) {
        supersede(d, "DECLARATION_SUPERSEDED");
    }

    /** {@link #supersede(HandoverDeclarationEntity)} journalisé sous {@code auditAction}. */
    private void supersede(HandoverDeclarationEntity d, String auditAction) {
        DeclarationStatus previous = d.getStatus();
        d.setStatus(DeclarationStatus.SUPERSEDED);
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, auditAction, null, Map.of("previousStatus", previous.name()));
        if (d.getDisputeType() != null) {
            // Le scan, le code ou la décision qui vient d'enregistrer l'étape prive le litige d'objet. Le
            // voyageur est l'auteur de cette preuve.
            UUID travelerId = bidRepository.findPartiesById(d.getBidId())
                    .map(BidRepository.BidParties::getTravelerId).orElse(null);
            eventPublisher.publishEvent(new DeclarationDisputeWithdrawnEvent(d.getBidId(), d.getDisputeType(),
                    travelerId));
        }
        changed(d, null);
    }

    // ── Interne ──────────────────────────────────────────────────────────────

    private void markReceived(HandoverDeclarationEntity d, UserEntity traveler, String photoKey, String auditAction) {
        BidEntity bid = loadBid(d.getBidId());
        ParcelTransitions.assertNotShoppingHandover(bid);
        requireAccepted(bid);
        requireReceivable(bid);
        String key = ParcelTransitions.validatedPhotoKey(bid, photoKey);
        applyReceived(d, bid, loadAnnouncement(bid), traveler, key, auditAction);
    }

    /** Gardes partagés de la remise : pas de signalement d'absence ouvert, pas de blocage (§ 5.1). */
    private void requireReceivable(BidEntity bid) {
        requireNoAbsenceReport(bid.getId(), DeclarationStage.HANDOVER);
        parcelTransitions.assertHandoverNotBlocked(bid);
    }

    /**
     * Effets d'un « Reçu » une fois les contrôles passés : remise du colis puis déclaration {@code CONFIRMED}. Une
     * remise déjà escaladée ({@code CONTESTED}, litige {@code HANDOVER_UNCONFIRMED}) est close et son litige retiré :
     * l'accord des deux parties (déclaration de l'expéditeur, confirmation du voyageur) est la preuve, comme le code
     * pour la livraison ({@link #applyDelivered}).
     */
    private void applyReceived(HandoverDeclarationEntity d, BidEntity bid, AnnouncementEntity announcement,
                               UserEntity traveler, String key, String auditAction) {
        parcelTransitions.markHandedOver(new ParcelTransitions.HandoverInput(bid, announcement, traveler.getId(),
                ScanMethod.DECLARATION, key, null, null, null, null, "DECLARATION"));
        closeContested(bid.getId(), DeclarationStage.HANDOVER);

        d.setStatus(DeclarationStatus.CONFIRMED);
        d.setRespondedAt(now());
        d.setResponsePhotoKey(key);
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, auditAction, traveler.getId(), Map.of("withPhoto", String.valueOf(key != null)));
        changed(d, traveler.getId());
    }

    /**
     * Effets d'une livraison validée (expéditeur ou échéance), colis relu en route sous le verrou : livraison du
     * colis (versement via {@code DeliveryConfirmedEvent}) puis déclaration close. La photo est celle de la
     * déclaration du voyageur, déjà validée.
     */
    private void applyDelivered(HandoverDeclarationEntity d, BidEntity bid, UUID actorId, DeclarationStatus status,
                                String auditAction) {
        UUID travelerId = loadAnnouncement(bid).getTravelerId();
        parcelTransitions.markDelivered(new ParcelTransitions.DeliveryInput(bid, travelerId, actorId,
                ScanMethod.DECLARATION, d.getDeclarationPhotoKey(), null, null, null, auditAction));
        // « Reçu » de l'expéditeur : un litige de livraison encore ouvert n'a plus d'objet.
        closeContested(bid.getId(), DeclarationStage.DELIVERY);

        d.setStatus(status);
        d.setRespondedAt(now());
        d.setNextReminderAt(null);
        HandoverDeclarationEntity saved = declarations.save(d);
        audit(saved, auditAction, actorId, Map.of());
        changed(saved, actorId);
    }

    /** Désaccord ou silence sur une livraison : déclaration {@code CONTESTED} et litige ouvert, aucun versement. */
    private void escalate(HandoverDeclarationEntity d, BidEntity bid, UUID actorId, String auditAction,
                          String disputeType) {
        d.setStatus(DeclarationStatus.CONTESTED);
        d.setNextReminderAt(null);
        d.setDisputeType(disputeType);
        declarations.save(d);
        // Le litige lui-même est créé et journalisé par disputes/ après le commit.
        audit(d, auditAction, actorId, Map.of("disputeType", disputeType));
        UUID travelerId = loadAnnouncement(bid).getTravelerId();
        eventPublisher.publishEvent(new DisputeOpenedEvent(bid.getId(), bid.getSenderId(), travelerId, disputeType));
        changed(d, actorId);
    }

    /**
     * Colis livrable par déclaration : en route ({@code HANDED_OVER}, {@code IN_TRANSIT}, {@code ARRIVED}). Déjà
     * {@code COMPLETED} (code saisi, autre réponse) : 409, jamais une seconde livraison.
     */
    private static void requireDeliverable(BidEntity bid) {
        if (bid.getStatus() == BidStatus.COMPLETED) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "parcel-already-delivered",
                    "problem.parcel-already-delivered");
        }
        if (!BidStatus.EN_ROUTE.contains(bid.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-deliverable",
                    "problem.bid-not-deliverable");
        }
    }

    /**
     * Fuseau de la livraison : celui de la ville d'arrivée (référentiel des villes, puis pays), celui du trajet
     * quand l'arrivée n'est pas renseignée.
     */
    public ZoneId deliveryZoneOf(AnnouncementEntity announcement) {
        String city = announcement.getArrivalCity();
        String country = announcement.getArrivalCountryCode();
        boolean known = (city != null && !city.isBlank()) || (country != null && !country.isBlank());
        String zone = known
                ? TripTimezones.resolve(city, country, TripTimezones.Lookup.of(announcementRepository))
                : null;
        return zone != null ? TripTimezones.zoneOf(zone) : zoneOf(announcement);
    }

    private static YadonyBusinessException listStale() {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "declaration-list-stale",
                "problem.declaration-list-stale");
    }

    private HandoverDeclarationEntity newDeclaration(BidEntity bid, DeclarationStage stage, DeclarationParty party) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        d.setBidId(bid.getId());
        d.setAnnouncementId(bid.getAnnouncementId());
        d.setStage(stage);
        d.setDeclaredBy(party);
        d.setReminderCount(0);
        return d;
    }

    private void requireEnabled() {
        properties.requireEnabled();
    }

    private UserEntity currentUser(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.user-not-found"));
    }

    private UUID bidIdOf(UUID declarationId) {
        return declarations.findBidIdById(declarationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "declaration-not-found",
                        "problem.declaration-not-found"));
    }

    private BidRepository.BidParties partiesOf(UUID bidId) {
        return bidRepository.findPartiesById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.bid-not-found.parcel"));
    }

    private static void requireSender(BidRepository.BidParties parties, UserEntity user) {
        if (!user.getId().equals(parties.getSenderId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.declaration-sender");
        }
    }

    private static void requireTraveler(BidRepository.BidParties parties, UserEntity user) {
        if (!user.getId().equals(parties.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.declaration-traveler");
        }
    }

    private BidEntity loadBid(UUID bidId) {
        return bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.bid-not-found.parcel"));
    }

    private AnnouncementEntity loadAnnouncement(BidEntity bid) {
        return announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
    }

    /** Déclaration relue sous verrou, qui doit être de cette étape et dans le statut attendu (sinon 409). */
    private HandoverDeclarationEntity loadOpen(UUID declarationId, DeclarationStage stage, DeclarationStatus expected) {
        HandoverDeclarationEntity d = declarations.findById(declarationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "declaration-not-found",
                        "problem.declaration-not-found"));
        if (d.getStage() != stage || d.getStatus() != expected) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "declaration-not-open",
                    "problem.declaration-not-open");
        }
        return d;
    }

    /**
     * Remise déclarable seulement sur un colis {@code ACCEPTED}. Le message dit pourquoi : une demande jamais acceptée
     * (en attente, refusée, expirée…) n'a jamais été « en attente de remise » (recette du 01/12, D-7) ; un colis déjà
     * remis ou annulé ne l'est plus. Même code {@code bid-not-accepted} dans les deux cas.
     */
    private static void requireAccepted(BidEntity bid) {
        if (bid.getStatus() != BidStatus.ACCEPTED) {
            String messageKey = neverAccepted(bid.getStatus())
                    ? "problem.bid-not-accepted.declaration-never-accepted"
                    : "problem.bid-not-accepted.declaration";
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-accepted", messageKey);
        }
    }

    /** Demande que le voyageur n'a jamais acceptée ; une annulation peut venir avant ou après l'acceptation. */
    private static boolean neverAccepted(BidStatus bidStatus) {
        // Nom distinct de « status » : ce fichier pose déjà d.setStatus(status) (statut de déclaration), et
        // AcceptanceFreezesPayoutTriggerTest le lirait alors comme un statut variable posé sur un colis.
        return bidStatus != BidStatus.CANCELLED && !BidStatus.ACCEPTED_OR_BEYOND.contains(bidStatus);
    }

    private void requireNoAbsenceReport(UUID bidId, DeclarationStage stage) {
        if (hasAbsenceReport(bidId, stage)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "absence-report-open",
                    "problem.absence-report-open");
        }
    }

    private boolean hasAbsenceReport(UUID bidId, DeclarationStage stage) {
        return absenceReportLookups.stream().anyMatch(l -> l.hasOpenAbsenceReport(bidId, stage));
    }

    private static ZoneId zoneOf(AnnouncementEntity announcement) {
        return TripTimezones.zoneOf(announcement.getTimezone());
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }

    private void audit(HandoverDeclarationEntity d, String action, UUID actorId, Map<String, Object> extra) {
        Map<String, Object> payload = new HashMap<>(extra);
        payload.put("bidId", d.getBidId().toString());
        payload.put("stage", d.getStage().name());
        payload.put("status", d.getStatus().name());
        auditService.log(AUDIT_ENTITY, d.getId(), action, actorId, Map.copyOf(payload));
    }

    private void changed(HandoverDeclarationEntity d, UUID actorId) {
        eventPublisher.publishEvent(new DeclarationChangedEvent(d.getId(), d.getBidId(), d.getStage(),
                d.getStatus(), actorId));
    }

    private void notify(UUID userId, NotificationText text, UUID bidId) {
        notificationDispatcher.notifyUser(userId, text.title(), text.body(),
                Map.of("type", NOTIFICATION_TYPE, "bidId", bidId.toString()));
    }
}
