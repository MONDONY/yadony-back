package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.PayoutTrigger;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import com.yadony.api.tracking.events.ParcelDepartedEvent;
import com.yadony.api.tracking.events.ParcelDepositedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Effets de la remise (colis {@code ACCEPTED} → {@code HANDED_OVER}) et de la livraison (→ {@code COMPLETED}),
 * partagés par le scan DEPART, le code de retrait, la déclaration confirmée et la décision admin : codes,
 * notifications, événements et versements identiques quelle que soit la preuve. L'appelant fait ses contrôles et
 * tient le verrou du colis ({@code bidRepository.lockForUpdate}) ; l'ordre des effets ne doit pas changer, le
 * paiement en dépend.
 */
@Component
public class ParcelTransitions {

    private static final Logger log = LoggerFactory.getLogger(ParcelTransitions.class);

    /** Livraison confirmée avant le départ du trajet (FLUTTER-CB). */
    public static final String TRIP_NOT_DEPARTED = "trip-not-departed";

    /** Un colis achat en ligne ne se remet que par la réception du voyageur (409). */
    public static final String SHOPPING_HANDOVER_BY_RECEPTION_ONLY = "shopping-handover-by-reception-only";

    /**
     * Refuse (409 {@code shopping-handover-by-reception-only}) toute remise d'un colis achat en ligne par un scan DEPART
     * ou une déclaration : l'expéditeur ne lui remet rien, le voyageur reçoit l'achat chez lui et le remet au transport
     * par la réception ({@code ShoppingService#confirmReception}, qui n'appelle pas cette garde). Sans effet pour un
     * colis ordinaire.
     */
    public static void assertNotShoppingHandover(BidEntity bid) {
        if (bid.getParcelKind() == ParcelKind.SHOPPING) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, SHOPPING_HANDOVER_BY_RECEPTION_ONLY,
                    "problem." + SHOPPING_HANDOVER_BY_RECEPTION_ONLY);
        }
    }

    /**
     * Remise à enregistrer.
     *
     * @param travelerId       auteur de l'étape et des audits (voyageur ou porteur) ; le versement au dépôt
     *                         va toujours au voyageur de {@code announcement}
     * @param photoKey         clé de photo déjà validée par l'appelant, nulle sans photo
     * @param offlineTimestamp heure d'un scan hors ligne (UTC), nulle sinon
     * @param auditSource      origine ajoutée à l'audit {@code SCAN_DEPART} ({@code "ADMIN"}…), nulle pour un scan
     * @param stepActorId      auteur posé sur l'étape ({@code tracking_events.actor_id}), nul hors scan
     * @param stepStoreId      magasin posé sur l'étape ({@code tracking_events.store_id}), nul hors magasin
     * @param atDepartureStore réception au magasin de départ (trajet avec magasin, drapeau allumé) : texte du code
     *                         « au magasin » et {@link ParcelDepartedEvent#atDepartureStore()}
     * @param arrivalStore     le trajet a aussi un magasin d'arrivée (variante du texte « au magasin »)
     */
    public record HandoverInput(BidEntity bid, AnnouncementEntity announcement, UUID travelerId, ScanMethod method,
                                String photoKey, BigDecimal gpsLat, BigDecimal gpsLon, String gpsLabel,
                                LocalDateTime offlineTimestamp, String auditSource, UUID stepActorId,
                                UUID stepStoreId, boolean atDepartureStore, boolean arrivalStore) {

        /** Remise sans auteur ni magasin sur l'étape (déclaration confirmée, décision admin). */
        public HandoverInput(BidEntity bid, AnnouncementEntity announcement, UUID travelerId, ScanMethod method,
                             String photoKey, BigDecimal gpsLat, BigDecimal gpsLon, String gpsLabel,
                             LocalDateTime offlineTimestamp, String auditSource) {
            this(bid, announcement, travelerId, method, photoKey, gpsLat, gpsLon, gpsLabel, offlineTimestamp,
                    auditSource, null, null, false, false);
        }
    }

    /**
     * Livraison à enregistrer.
     *
     * @param travelerId  voyageur du colis, destinataire du versement
     * @param actorId     auteur de l'audit (voyageur, expéditeur, admin)
     * @param photoKey    clé de photo déjà validée par l'appelant, nulle sans photo
     * @param auditAction action d'audit ({@code DELIVERY_CONFIRMED} pour le code de retrait)
     * @param stepActorId auteur posé sur l'étape ({@code tracking_events.actor_id}), nul hors scan
     * @param stepStoreId magasin posé sur l'étape ({@code tracking_events.store_id}), nul hors magasin
     */
    public record DeliveryInput(BidEntity bid, UUID travelerId, UUID actorId, ScanMethod method, String photoKey,
                                BigDecimal gpsLat, BigDecimal gpsLon, String gpsLabel, String auditAction,
                                UUID stepActorId, UUID stepStoreId) {

        /** Livraison sans auteur ni magasin sur l'étape (déclaration confirmée, décision admin). */
        public DeliveryInput(BidEntity bid, UUID travelerId, UUID actorId, ScanMethod method, String photoKey,
                             BigDecimal gpsLat, BigDecimal gpsLon, String gpsLabel, String auditAction) {
            this(bid, travelerId, actorId, method, photoKey, gpsLat, gpsLon, gpsLabel, auditAction, null, null);
        }
    }

    private final com.yadony.api.matching.BidRepository bidRepository;
    private final UserRepository userRepository;
    private final TrackingEventRepository trackingEventRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final NotificationDispatcher notificationDispatcher;
    private final MessagesResolver messagesResolver;

    /** Numéro de l'expéditeur pour reconnaître « destinataire = expéditeur » ; absent, seul l'identifiant compte. */
    private com.yadony.api.auth.FirebaseContactService firebaseContact;

    /** Prévenus de chaque remise ({@link HandoverBlocker#onHandover}) ; aucun tant que Spring ne les a pas injectés. */
    private List<HandoverBlocker> handoverBlockers = List.of();

    /** Mode recette (FLUTTER-FA) ; fermé tant que Spring ne l'a pas injecté. */
    private com.yadony.api.common.RecetteMode recetteMode = com.yadony.api.common.RecetteMode.disabled();

    public ParcelTransitions(com.yadony.api.matching.BidRepository bidRepository,
                             UserRepository userRepository,
                             TrackingEventRepository trackingEventRepository,
                             AuditService auditService,
                             ApplicationEventPublisher eventPublisher,
                             NotificationDispatcher notificationDispatcher,
                             MessagesResolver messagesResolver) {
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.trackingEventRepository = trackingEventRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.notificationDispatcher = notificationDispatcher;
        this.messagesResolver = messagesResolver;
    }

    @Autowired(required = false)
    void setFirebaseContact(com.yadony.api.auth.FirebaseContactService firebaseContact) {
        this.firebaseContact = firebaseContact;
    }

    @Autowired(required = false)
    void setHandoverBlockers(List<HandoverBlocker> handoverBlockers) {
        this.handoverBlockers = List.copyOf(handoverBlockers);
    }

    @Autowired
    void setRecetteMode(com.yadony.api.common.RecetteMode recetteMode) {
        this.recetteMode = recetteMode;
    }

    /**
     * Remise du colis : étape DEPART insérée (violation d'unicité levée ici, avant tout effet), audit
     * {@code SCAN_DEPART}, colis {@code HANDED_OVER}, {@link HandoverBlocker#onHandover}, puis, sans code de retrait,
     * code + notification {@code CONFIRMATION_CODE_READY} + {@link ParcelDepartedEvent}, et pour un colis payé au
     * dépôt {@link ParcelDepositedEvent}. Précondition : colis {@code ACCEPTED}, verrou pris par l'appelant.
     */
    public TrackingEventEntity markHandedOver(HandoverInput in) {
        BidEntity bid = in.bid();
        TrackingEventEntity event = new TrackingEventEntity();
        event.setBidId(bid.getId());
        event.setEventType(TrackingEventType.DEPART);
        event.setScannedAt(LocalDateTime.now(ZoneOffset.UTC));
        event.setGpsLat(in.gpsLat());
        event.setGpsLon(in.gpsLon());
        event.setGpsLabel(cleanGpsLabel(in.gpsLabel()));
        event.setPhotoUrl(in.photoKey());
        event.setScanMethod(in.method());
        event.setActorId(in.stepActorId());
        event.setStoreId(in.stepStoreId());
        if (in.offlineTimestamp() != null) {
            event.setOfflineTimestamp(in.offlineTimestamp());
            event.setSyncedAt(LocalDateTime.now(ZoneOffset.UTC));
        }
        trackingEventRepository.save(event);
        // Insert immédiat : une violation d'unicité éclate ici, avant le moindre effet
        // (audit, code, notification), et annule toute la transaction.
        trackingEventRepository.flush();

        String offline = String.valueOf(in.offlineTimestamp() != null);
        Map<String, Object> scanAudit = new HashMap<>(Map.of(
                "bidId", bid.getId().toString(),
                "eventType", TrackingEventType.DEPART.name(),
                "offline", offline));
        if (in.auditSource() != null) {
            scanAudit.put("source", in.auditSource());
        }
        auditService.log("TRACKING_EVENT", event.getId(), "SCAN_" + TrackingEventType.DEPART,
                in.travelerId(), Map.copyOf(scanAudit));

        bid.setStatus(BidStatus.HANDED_OVER);
        HandoverScan handover = new HandoverScan(bid.getId(), in.travelerId(), event.getId(),
                scanMethodName(event), in.photoKey(), event.getOfflineTimestamp(),
                in.gpsLat(), in.gpsLon());
        handoverBlockers.forEach(blocker -> blocker.onHandover(handover));
        if (bid.getConfirmationCode() == null) {
            String code = com.yadony.api.matching.PickupCodes.newCode();
            bid.setConfirmationCode(code);
            bid.setConfirmationCodeAttempts(0);
            bid.setConfirmationCodeExpiry(com.yadony.api.matching.ArrivalRules.pickupCodeExpiry(in.announcement()));
            // Variante selon le destinataire : nom saisi, sans nom, ou l'expéditeur lui-même.
            boolean recipientIsSender = com.yadony.api.matching.RecipientIsSender.resolve(
                    bid, userRepository.findById(bid.getSenderId()).orElse(null), firebaseContact);
            // Trajet avec magasin de départ : cette remise est la réception au magasin, pas la remise au voyageur.
            var senderMessages = notificationDispatcher.messagesFor(bid.getSenderId());
            var text = in.atDepartureStore()
                    ? com.yadony.api.notifications.NotificationTexts.confirmationCodeReadyAtStore(senderMessages,
                            bid.getRecipientName(), recipientIsSender, in.arrivalStore())
                    : com.yadony.api.notifications.NotificationTexts.confirmationCodeReady(senderMessages,
                            bid.getRecipientName(), recipientIsSender);
            notificationDispatcher.notifyUser(
                    bid.getSenderId(),
                    text.title(),
                    text.body(),
                    Map.of("type", "CONFIRMATION_CODE_READY", "bidId", bid.getId().toString()));
            auditService.log("TRACKING_CONFIRMATION_CODE", bid.getId(), "CODE_GENERATED",
                    in.travelerId(), Map.of("bidId", bid.getId().toString()));
            // Le destinataire qui suit le colis dans l'app voit désormais son code.
            eventPublisher.publishEvent(new ParcelDepartedEvent(bid.getId(), in.atDepartureStore()));
        }
        // Colis payé au dépôt : DEPART créé + passage HANDED_OVER = dépôt chez le transporteur, une
        // seule fois (un rejeu est renvoyé par l'appelant sans arriver ici). Hors du bloc du code de
        // retrait : un code déjà présent ne doit pas retenir le versement. payments verse après le
        // commit, jamais dans cette transaction.
        if (bid.getPayoutTrigger() == PayoutTrigger.DEPOSIT) {
            auditService.log("BID", bid.getId(), "PARCEL_DEPOSITED", in.travelerId(), Map.of(
                    "bidId", bid.getId().toString(),
                    "trackingEventId", String.valueOf(event.getId()),
                    "offline", offline));
            // Versement au voyageur du trajet, même quand le porteur de la société a scanné.
            eventPublisher.publishEvent(new ParcelDepositedEvent(bid.getId(), bid.getSenderId(),
                    in.announcement().getTravelerId()));
        }
        bidRepository.save(bid);
        return event;
    }

    /**
     * Livraison du colis : code de retrait effacé, colis {@code COMPLETED}, étape ARRIVEE,
     * {@link DeliveryConfirmedEvent} (versement du voyageur), audit {@code auditAction}. Verrou pris par l'appelant.
     */
    public TrackingEventEntity markDelivered(DeliveryInput in) {
        BidEntity bid = in.bid();
        bid.setConfirmationCode(null);
        bid.setConfirmationCodeExpiry(null);
        bid.setConfirmationCodeAttempts(0);
        bid.setConfirmationCodePublicEnabled(false);
        bid.setStatus(BidStatus.COMPLETED);
        bidRepository.save(bid);

        TrackingEventEntity event = new TrackingEventEntity();
        event.setBidId(bid.getId());
        event.setEventType(TrackingEventType.ARRIVEE);
        event.setScannedAt(LocalDateTime.now(ZoneOffset.UTC));
        event.setPhotoUrl(in.photoKey());
        event.setScanMethod(in.method());
        // Lieu de l'arrivée, comme pour les autres étapes (FLUTTER-2A).
        event.setGpsLat(in.gpsLat());
        event.setGpsLon(in.gpsLon());
        event.setGpsLabel(cleanGpsLabel(in.gpsLabel()));
        event.setActorId(in.stepActorId());
        event.setStoreId(in.stepStoreId());
        trackingEventRepository.save(event);

        // Scan fait par le voyageur lui-même (QR ou numéro saisi), sur une étape qu'il signe ou sans signataire :
        // ni déclaration confirmée, ni décision admin, ni magasinier.
        boolean scanMethod = in.method() == ScanMethod.QR || in.method() == ScanMethod.MANUAL;
        boolean confirmedByTraveler = scanMethod && in.travelerId().equals(in.actorId())
                && (in.stepActorId() == null || in.stepActorId().equals(in.travelerId()));
        eventPublisher.publishEvent(new DeliveryConfirmedEvent(bid.getId(), bid.getSenderId(), in.travelerId(),
                confirmedByTraveler));

        auditService.log("TRACKING_DELIVERY_CONFIRMED", event.getId(), in.auditAction(),
                in.actorId(), Map.of("bidId", bid.getId().toString()));
        return event;
    }

    /**
     * Le colis ne peut être livré qu'une fois le trajet parti (FLUTTER-CB). Le code de
     * retrait existe dès la remise (scan DEPART), souvent la veille : le saisir avant le
     * départ terminait le colis et, pour un paiement carte, libérait le séquestre au
     * voyageur avant le transport. Règle de départ unique : {@code DepartureRules}
     * (date + heure dans le fuseau du trajet ; sans heure, le lendemain du jour de départ).
     * Les statuts IN_TRANSIT et ARRIVED ne suffisent pas : le voyageur les pose lui-même,
     * sans contrôle de date.
     */
    public void assertTripDeparted(BidEntity bid, AnnouncementEntity announcement, UserEntity actor) {
        if (com.yadony.api.matching.DepartureRules.hasDeparted(announcement, Instant.now())) {
            return;
        }
        // Mode recette (FLUTTER-FA, staging seulement) : un voyageur testeur valide la
        // livraison sans attendre le départ, pour dérouler la chaîne complète dans la journée.
        if (recetteMode.appliesTo(actor)) {
            log.warn("Mode recette : livraison acceptée avant le départ du trajet, bidId={}", bid.getId());
            recetteMode.recordBypass(com.yadony.api.common.RecetteMode.ACTION_DELIVERY_BEFORE_DEPARTURE,
                    bid.getId(), actor.getId(), Map.of(
                            "bidId", bid.getId().toString(),
                            "announcementId", announcement.getId().toString(),
                            "bidStatus", bid.getStatus().name()));
            return;
        }
        log.warn("Livraison refusée avant le départ du trajet : bidId={}", bid.getId());
        auditService.log("TRACKING_EVENT", bid.getId(), "DELIVERY_REFUSED_TRIP_NOT_DEPARTED",
                actor.getId(), Map.of(
                        "bidId", bid.getId().toString(),
                        "bidStatus", bid.getStatus().name()));
        throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, TRIP_NOT_DEPARTED,
                "problem.trip-not-departed.resolved", messagesResolver.forRequest().get("problem.trip-not-departed"));
    }

    /**
     * Une demande en cours sur le colis retient la remise : déclaration d'absence de l'expéditeur
     * contestée ou confirmée (une déclaration encore en attente est levée une fois la remise enregistrée,
     * {@link HandoverBlocker#onHandover}), supplément de prix en attente de l'expéditeur, modification du colis
     * en attente du voyageur ou d'un paiement. Tous les {@link HandoverBlocker} sont consultés, dans l'ordre
     * ({@code @Order}), jusqu'au premier qui bloque (409). Garde unique de la remise, quelle qu'en soit la preuve
     * (scan DEPART, déclaration confirmée) : à appeler sous le verrou du colis, que la création d'un supplément,
     * d'une modification ou d'une déclaration d'absence prend aussi. Le 409 n'est pas définitif pour l'app : un
     * scan hors ligne reste en file et se rejoue plus tard. Seul un colis ACCEPTED est concerné.
     */
    public void assertHandoverNotBlocked(BidEntity bid) {
        if (bid.getStatus() != BidStatus.ACCEPTED) {
            return;
        }
        for (HandoverBlocker blocker : handoverBlockers) {
            Optional<String> code = blocker.blockingCode(bid.getId());
            if (code.isPresent()) {
                log.info("Remise du colis {} refusée : {}", bid.getId(), code.get());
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

    /**
     * La photo envoyée par le client doit être une clé S3 interne du colis ({@code tracking/{bidId}/...}), nulle
     * si absente. Les URL absolues sont refusées : elles seraient affichées telles quelles sur la page publique du
     * destinataire. Règle unique pour le scan, le code et la déclaration.
     */
    public static String validatedPhotoKey(BidEntity bid, String photoKey) {
        if (photoKey == null || photoKey.isBlank()) return null;
        String expectedPrefix = "tracking/" + bid.getId() + "/";
        if (photoKey.startsWith("http://") || photoKey.startsWith("https://")
                || photoKey.contains("..")
                || !photoKey.startsWith(expectedPrefix)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-url",
                    "problem.invalid-photo-url.l-url-de-la-photo-doit-etre-une");
        }
        return photoKey;
    }

    static String scanMethodName(TrackingEventEntity e) {
        return e.getScanMethod() != null ? e.getScanMethod().name() : null;
    }

    static String cleanGpsLabel(String label) {
        if (label == null || label.isBlank()) return null;
        String trimmed = label.trim();
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }
}
