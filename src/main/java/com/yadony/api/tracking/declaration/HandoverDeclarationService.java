package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TripTimezones;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.notifications.NotificationText;
import com.yadony.api.notifications.NotificationTexts;
import com.yadony.api.tracking.AbsenceReportLookup;
import com.yadony.api.tracking.HandoverBlocker;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import com.yadony.api.tracking.declaration.events.DeclarationChangedEvent;
import com.yadony.api.tracking.declaration.events.DeclarationDisputeWithdrawnEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Déclarations de remise (§ 5.1) : l'expéditeur dit avoir donné son colis, le voyageur confirme (mêmes effets
 * qu'un scan DEPART, via {@link ParcelTransitions}) ou dément (litige {@code HANDOVER_DENIED}). Ne dépend jamais
 * de {@code TrackingService} : c'est lui qui appelle {@link #supersedeIfOpen} après un scan ou un code.
 *
 * <p>Toute écriture se fait sous le verrou du colis ({@code bidRepository.lockForUpdate}), propriété vérifiée
 * avant le verrou par projections scalaires, puis colis et déclaration relus.
 */
@Service
@Transactional
public class HandoverDeclarationService {

    private static final Logger log = LoggerFactory.getLogger(HandoverDeclarationService.class);

    static final String NOTIFICATION_TYPE = "HANDOVER_CONFIRMATION_PENDING";
    private static final String AUDIT_ENTITY = "HANDOVER_DECLARATION";

    private final HandoverDeclarationRepository declarations;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final ParcelTransitions parcelTransitions;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final NotificationDispatcher notificationDispatcher;
    private final DeclarationProperties properties;
    private final List<AbsenceReportLookup> absenceReportLookups;
    private final List<HandoverBlocker> handoverBlockers;
    private final MessagesResolver messagesResolver;
    private final Clock clock;

    @Autowired
    public HandoverDeclarationService(HandoverDeclarationRepository declarations,
                                      BidRepository bidRepository,
                                      AnnouncementRepository announcementRepository,
                                      UserRepository userRepository,
                                      ParcelTransitions parcelTransitions,
                                      AuditService auditService,
                                      ApplicationEventPublisher eventPublisher,
                                      NotificationDispatcher notificationDispatcher,
                                      DeclarationProperties properties,
                                      List<AbsenceReportLookup> absenceReportLookups,
                                      List<HandoverBlocker> handoverBlockers,
                                      MessagesResolver messagesResolver) {
        this(declarations, bidRepository, announcementRepository, userRepository, parcelTransitions, auditService,
                eventPublisher, notificationDispatcher, properties, absenceReportLookups, handoverBlockers,
                messagesResolver, Clock.systemUTC());
    }

    HandoverDeclarationService(HandoverDeclarationRepository declarations,
                               BidRepository bidRepository,
                               AnnouncementRepository announcementRepository,
                               UserRepository userRepository,
                               ParcelTransitions parcelTransitions,
                               AuditService auditService,
                               ApplicationEventPublisher eventPublisher,
                               NotificationDispatcher notificationDispatcher,
                               DeclarationProperties properties,
                               List<AbsenceReportLookup> absenceReportLookups,
                               List<HandoverBlocker> handoverBlockers,
                               MessagesResolver messagesResolver,
                               Clock clock) {
        this.declarations = declarations;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.parcelTransitions = parcelTransitions;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.notificationDispatcher = notificationDispatcher;
        this.properties = properties;
        this.absenceReportLookups = List.copyOf(absenceReportLookups);
        this.handoverBlockers = List.copyOf(handoverBlockers);
        this.messagesResolver = messagesResolver;
        this.clock = clock;
    }

    // ── Expéditeur ───────────────────────────────────────────────────────────

    /**
     * Question « Avez-vous remis votre colis ? » posée par la tâche des relances : déclaration {@code ASKED}
     * relancée tout de suite (hors pause de nuit). Une déclaration déjà ouverte est rendue telle quelle.
     */
    public HandoverDeclarationEntity askSender(UUID bidId) {
        requireEnabled();
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER);
        if (open.isPresent()) {
            return open.get();
        }
        requireAccepted(bid);
        requireNoAbsenceReport(bidId);
        AnnouncementEntity announcement = loadAnnouncement(bid);

        HandoverDeclarationEntity d = newDeclaration(bid);
        d.setStatus(DeclarationStatus.ASKED);
        d.setNextReminderAt(ReminderSchedule.outOfQuietHours(now(), zoneOf(announcement),
                properties.quietStart(), properties.quietEnd()));
        d = declarations.save(d);
        audit(d, "HANDOVER_ASKED", null, Map.of());
        changed(d, null);
        return d;
    }

    /**
     * « J'ai donné mon colis », spontané ou en réponse à la question : déclaration {@code PENDING}, voyageur
     * prévenu et relancé tout de suite. Idempotent : une déclaration déjà faite est rendue telle quelle.
     */
    public HandoverDeclarationEntity declareHandedOver(UUID bidId, String senderFirebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(senderFirebaseUid);
        BidRepository.BidParties parties = partiesOf(bidId);
        requireSender(parties, sender);

        bidRepository.lockForUpdate(bidId);
        BidEntity bid = loadBid(bidId);
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER);
        if (open.isPresent() && open.get().getStatus() != DeclarationStatus.ASKED) {
            return open.get();
        }
        requireAccepted(bid);
        requireNoAbsenceReport(bidId);
        AnnouncementEntity announcement = loadAnnouncement(bid);

        HandoverDeclarationEntity d = open.orElseGet(() -> newDeclaration(bid));
        LocalDateTime now = now();
        d.setStatus(DeclarationStatus.PENDING);
        d.setDeclarerId(sender.getId());
        d.setDeclaredAt(now);
        d.setReminderCount(0);
        d.setNextReminderAt(ReminderSchedule.outOfQuietHours(now, zoneOf(announcement),
                properties.quietStart(), properties.quietEnd()));
        d = declarations.save(d);
        audit(d, "HANDOVER_DECLARED", sender.getId(), Map.of());
        changed(d, sender.getId());

        UUID travelerId = announcement.getTravelerId();
        NotificationText text = NotificationTexts.handoverDeclared(
                notificationDispatcher.messagesFor(travelerId), sender.getFirstName());
        notify(travelerId, text, bidId);
        return d;
    }

    /** « Pas encore » : la question reste posée, prochaine relance selon le rythme (§ 5.7). */
    public void answerNotYet(UUID declarationId, String firebaseUid) {
        requireEnabled();
        UserEntity sender = currentUser(firebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireSender(partiesOf(bidId), sender);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStatus.ASKED);
        BidEntity bid = loadBid(bidId);
        AnnouncementEntity announcement = loadAnnouncement(bid);
        d.setNextReminderAt(ReminderSchedule.nextAfter(now(), d.getReminderCount(), properties, zoneOf(announcement)));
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
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStatus.DENIED);
        d.setStatus(DeclarationStatus.WITHDRAWN);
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
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStatus.PENDING);
        markReceived(d, traveler, photoKey, "HANDOVER_CONFIRMED");
        return d;
    }

    /** « Pas reçu » : déclaration {@code DENIED}, litige {@code HANDOVER_DENIED} ouvert, expéditeur prévenu. */
    public HandoverDeclarationEntity denyHandover(UUID declarationId, String travelerFirebaseUid) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStatus.PENDING);
        BidEntity bid = loadBid(bidId);
        requireAccepted(bid);

        d.setStatus(DeclarationStatus.DENIED);
        d.setRespondedAt(now());
        d.setNextReminderAt(null);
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
     * Le voyageur corrige « Pas reçu » en « Reçu » tant que le litige n'est pas tranché : mêmes effets qu'une
     * confirmation, et le litige {@code HANDOVER_DENIED} est fermé.
     */
    public void correctToReceived(UUID declarationId, String travelerFirebaseUid, String photoKey) {
        requireEnabled();
        UserEntity traveler = currentUser(travelerFirebaseUid);
        UUID bidId = bidIdOf(declarationId);
        requireTraveler(partiesOf(bidId), traveler);

        bidRepository.lockForUpdate(bidId);
        HandoverDeclarationEntity d = loadOpen(declarationId, DeclarationStatus.DENIED);
        markReceived(d, traveler, photoKey, "HANDOVER_CORRECTED_TO_RECEIVED");
        eventPublisher.publishEvent(new DeclarationDisputeWithdrawnEvent(bidId, DisputeTypes.HANDOVER_DENIED,
                traveler.getId()));
    }

    // ── Scan ou code arrivé entre-temps ──────────────────────────────────────

    /**
     * Un scan DEPART ou un code de retrait vient d'enregistrer l'étape : la déclaration ouverte de cette étape
     * n'a plus d'objet ({@code SUPERSEDED}) ; démentie, son litige est retiré
     * ({@link DeclarationDisputeWithdrawnEvent}). Appelé sous le verrou du colis tenu par
     * l'appelant ; actif même drapeau éteint (une déclaration faite avant l'extinction se clôt quand même).
     */
    public void supersedeIfOpen(UUID bidId, DeclarationStage stage) {
        Optional<HandoverDeclarationEntity> open = declarations.findOpenByBidIdAndStage(bidId, stage);
        if (open.isEmpty()) {
            return;
        }
        HandoverDeclarationEntity d = open.get();
        DeclarationStatus previous = d.getStatus();
        d.setStatus(DeclarationStatus.SUPERSEDED);
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, "DECLARATION_SUPERSEDED", null, Map.of("previousStatus", previous.name()));
        if (previous == DeclarationStatus.DENIED) {
            // Le démenti avait ouvert un litige : le scan, le code ou la décision qui vient d'enregistrer
            // l'étape le prive d'objet. Le voyageur est l'auteur de cette preuve.
            UUID travelerId = bidRepository.findPartiesById(bidId)
                    .map(BidRepository.BidParties::getTravelerId).orElse(null);
            eventPublisher.publishEvent(new DeclarationDisputeWithdrawnEvent(bidId, deniedDisputeType(stage),
                    travelerId));
        }
        changed(d, null);
    }

    /** Type du litige ouvert par le démenti d'une déclaration de cette étape. */
    private static String deniedDisputeType(DeclarationStage stage) {
        return stage == DeclarationStage.HANDOVER
                ? DisputeTypes.HANDOVER_DENIED
                : DisputeTypes.DELIVERY_DENIED_CONTESTED;
    }

    // ── Interne ──────────────────────────────────────────────────────────────

    private void markReceived(HandoverDeclarationEntity d, UserEntity traveler, String photoKey, String auditAction) {
        BidEntity bid = loadBid(d.getBidId());
        requireAccepted(bid);
        requireNoAbsenceReport(bid.getId());
        requireNoHandoverBlocker(bid);
        String key = validatedPhotoKey(bid, photoKey);
        AnnouncementEntity announcement = loadAnnouncement(bid);

        parcelTransitions.markHandedOver(new ParcelTransitions.HandoverInput(bid, announcement, traveler.getId(),
                ScanMethod.DECLARATION, key, null, null, null, null, "DECLARATION"));

        d.setStatus(DeclarationStatus.CONFIRMED);
        d.setRespondedAt(now());
        d.setResponsePhotoKey(key);
        d.setNextReminderAt(null);
        declarations.save(d);
        audit(d, auditAction, traveler.getId(), Map.of("withPhoto", String.valueOf(key != null)));
        changed(d, traveler.getId());
    }

    private HandoverDeclarationEntity newDeclaration(BidEntity bid) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        d.setBidId(bid.getId());
        d.setAnnouncementId(bid.getAnnouncementId());
        d.setStage(DeclarationStage.HANDOVER);
        d.setDeclaredBy(DeclarationParty.SENDER);
        d.setReminderCount(0);
        return d;
    }

    private void requireEnabled() {
        if (!properties.enabled()) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                    "problem.feature-disabled.declarations");
        }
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

    /** Déclaration relue sous verrou, qui doit être une remise dans le statut attendu (sinon 409). */
    private HandoverDeclarationEntity loadOpen(UUID declarationId, DeclarationStatus expected) {
        HandoverDeclarationEntity d = declarations.findById(declarationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "declaration-not-found",
                        "problem.declaration-not-found"));
        if (d.getStage() != DeclarationStage.HANDOVER || d.getStatus() != expected) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "declaration-not-open",
                    "problem.declaration-not-open");
        }
        return d;
    }

    private static void requireAccepted(BidEntity bid) {
        if (bid.getStatus() != BidStatus.ACCEPTED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-accepted",
                    "problem.bid-not-accepted.declaration");
        }
    }

    private void requireNoAbsenceReport(UUID bidId) {
        for (AbsenceReportLookup lookup : absenceReportLookups) {
            if (lookup.hasOpenAbsenceReport(bidId, DeclarationStage.HANDOVER)) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "absence-report-open",
                        "problem.absence-report-open");
            }
        }
    }

    /** Même garde que le scan DEPART : un supplément de prix ou une modification en attente bloque la remise. */
    private void requireNoHandoverBlocker(BidEntity bid) {
        for (HandoverBlocker blocker : handoverBlockers) {
            Optional<String> code = blocker.blockingCode(bid.getId());
            if (code.isPresent()) {
                log.info("Confirmation de remise du colis {} refusée : {}", bid.getId(), code.get());
                Map<String, Object> props = Map.of("bidId", bid.getId().toString());
                throw blocker.messageKey() != null
                        ? YadonyBusinessException.localized(HttpStatus.CONFLICT, code.get(),
                                "problem.handover-blocked.resolved", props,
                                messagesResolver.forRequest().get(blocker.messageKey()))
                        : YadonyBusinessException.localized(HttpStatus.CONFLICT, code.get(),
                                "problem.handover-blocked.pending-request", props);
            }
        }
    }

    /** Même règle que le scan : clé interne du colis ({@code tracking/{bidId}/…}), jamais une URL. */
    private static String validatedPhotoKey(BidEntity bid, String photoKey) {
        if (photoKey == null || photoKey.isBlank()) {
            return null;
        }
        String expectedPrefix = "tracking/" + bid.getId() + "/";
        if (photoKey.startsWith("http://") || photoKey.startsWith("https://")
                || photoKey.contains("..") || !photoKey.startsWith(expectedPrefix)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-url",
                    "problem.invalid-photo-url.l-url-de-la-photo-doit-etre-une");
        }
        return photoKey;
    }

    private static ZoneId zoneOf(AnnouncementEntity announcement) {
        return TripTimezones.zoneOf(announcement.getTimezone());
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(java.time.ZoneOffset.UTC));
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
