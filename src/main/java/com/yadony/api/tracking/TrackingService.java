package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.PaymentStatus;
import com.yadony.api.tracking.dto.ConfirmCodeResponse;
import com.yadony.api.tracking.dto.ConfirmDeliveryRequest;
import com.yadony.api.tracking.dto.QrCodeResponse;
import com.yadony.api.tracking.dto.QrScanRequest;
import com.yadony.api.tracking.dto.TrackingEventResponse;
import com.yadony.api.tracking.dto.TrackingSearchResponse;
import com.yadony.api.tracking.dto.TripScanHistoryEntryDto;
import com.yadony.api.tracking.events.ConfirmationCodeBlockedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import com.yadony.api.tracking.events.LateHandoverScanEvent;
import com.yadony.api.tracking.events.ParcelDepartedEvent;
import com.yadony.api.tracking.events.ParcelDepositedEvent;
import com.yadony.api.tracking.events.ParcelInTransitEvent;
import com.yadony.api.tracking.events.StoreArrivalRecordedEvent;
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.matching.PayoutTrigger;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.matching.reception.ReceptionLinkStatus;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    /** Livraison confirmée avant le départ du trajet (FLUTTER-CB). */
    static final String TRIP_NOT_DEPARTED = "trip-not-departed";

    /** Arrivée au magasin (STORE_ARRIVAL) sur un trajet sans magasin d'arrivée, ou drapeau éteint. */
    static final String NO_ARRIVAL_STORE = "no-arrival-store";

    /** Arrivée au magasin d'un colis jamais remis (encore ACCEPTED). */
    static final String BID_NOT_DEPARTED = "bid-not-departed";

    private final BidRepository bidRepository;
    private final PaymentRepository paymentRepository;
    private final UserRepository userRepository;
    private final AnnouncementRepository announcementRepository;
    private final TrackingEventRepository trackingEventRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final com.yadony.api.common.StorageService storageService;
    private final NotificationDispatcher notificationDispatcher;
    private final MessagesResolver messagesResolver;
    private final BidRecipientLinkRepository recipientLinkRepository;
    /** Droits par côté (créateur, porteur, magasinier). */
    private final TrackingActorPolicy actorPolicy;

    static final int MAX_CODE_ATTEMPTS = 3;
    static final int MAX_CODE_REFRESHES_PER_DAY = 5;

    @Value("${app.base-url}")
    private String appBaseUrl;

    /**
     * Numéro de suivi obligatoire à la remise du colis (DEPART). Éteint par défaut : les apps
     * déjà installées ne l'envoient pas. À allumer quand la nouvelle version est déployée.
     */
    @Value("${yadony.tracking.require-number-on-depart:false}")
    private boolean requireNumberOnDepart;

    public TrackingService(BidRepository bidRepository,
                           PaymentRepository paymentRepository,
                           UserRepository userRepository,
                           AnnouncementRepository announcementRepository,
                           TrackingEventRepository trackingEventRepository,
                           AuditService auditService,
                           ApplicationEventPublisher eventPublisher,
                           com.yadony.api.common.StorageService storageService,
                           NotificationDispatcher notificationDispatcher,
                           MessagesResolver messagesResolver,
                           BidRecipientLinkRepository recipientLinkRepository,
                           TrackingActorPolicy actorPolicy) {
        this.bidRepository = bidRepository;
        this.paymentRepository = paymentRepository;
        this.userRepository = userRepository;
        this.announcementRepository = announcementRepository;
        this.trackingEventRepository = trackingEventRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.storageService = storageService;
        this.notificationDispatcher = notificationDispatcher;
        this.messagesResolver = messagesResolver;
        this.recipientLinkRepository = recipientLinkRepository;
        this.actorPolicy = actorPolicy;
    }

    /** Numéro de l'expéditeur pour reconnaître « destinataire = expéditeur » ; absent, seul l'identifiant compte. */
    private com.yadony.api.auth.FirebaseContactService firebaseContact;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFirebaseContact(com.yadony.api.auth.FirebaseContactService firebaseContact) {
        this.firebaseContact = firebaseContact;
    }

    /** Raisons de bloquer la remise (supplément de prix, modification du colis) ; aucune tant que Spring ne les a pas injectées. */
    private List<HandoverBlocker> handoverBlockers = List.of();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHandoverBlockers(List<HandoverBlocker> handoverBlockers) {
        this.handoverBlockers = List.copyOf(handoverBlockers);
    }

    /** Retards annoncés (fin de fourchette hors bateau, lue au renouvellement du code) ; absent hors Spring. */
    private com.yadony.api.matching.TripDelayRepository tripDelayRepository;

    @org.springframework.beans.factory.annotation.Autowired
    void setTripDelayRepository(com.yadony.api.matching.TripDelayRepository tripDelayRepository) {
        this.tripDelayRepository = tripDelayRepository;
    }

    /** Paramètre du QR d'un colis payé au dépôt qui porte son jeton secret ({@code bids.qr_token}). */
    static final String DEPOSIT_QR_TOKEN_PARAM = "k";

    /**
     * Registre des photos réellement téléversées (colis, auteur) ; absent hors Spring : un dépôt payé est alors
     * refusé faute de preuve (jamais l'inverse).
     */
    private com.yadony.api.common.media.MediaUploadRepository mediaUploads;

    @org.springframework.beans.factory.annotation.Autowired
    void setMediaUploadRepository(com.yadony.api.common.media.MediaUploadRepository mediaUploads) {
        this.mediaUploads = mediaUploads;
    }

    /** Mode recette (FLUTTER-FA) ; fermé tant que Spring ne l'a pas injecté. */
    private com.yadony.api.common.RecetteMode recetteMode = com.yadony.api.common.RecetteMode.disabled();

    @org.springframework.beans.factory.annotation.Autowired
    void setRecetteMode(com.yadony.api.common.RecetteMode recetteMode) {
        this.recetteMode = recetteMode;
    }

    private TrackingActorPolicy.ScanActor assertCanScan(AnnouncementEntity announcement, UserEntity user,
                                                        TrackingSide side, String forbiddenKey) {
        return actorPolicy.assertCanScan(announcement, user, side, "forbidden", forbiddenKey);
    }

    /**
     * Un scan fait par le porteur ou par un magasinier, et non par le créateur, laisse en plus une trace à son nom
     * ({@code tracking_events.actor_id} et {@code store_id} portent aussi l'auteur et le magasin depuis V411).
     */
    private void auditDelegatedScan(AnnouncementEntity announcement, TrackingActorPolicy.ScanActor actor,
                                    BidEntity bid, TrackingEventType eventType) {
        if (actor.kind() == TrackingActorPolicy.ActorKind.CARRIER) {
            auditService.log("BID", bid.getId(), "TRACKING_SCAN_BY_CARRIER", actor.actorId(), Map.of(
                    "eventType", eventType.name(),
                    "announcementId", announcement.getId().toString()));
        } else if (actor.kind() == TrackingActorPolicy.ActorKind.STOREKEEPER) {
            auditService.log("BID", bid.getId(), "TRACKING_SCAN_BY_STOREKEEPER", actor.actorId(), Map.of(
                    "eventType", eventType.name(),
                    "announcementId", announcement.getId().toString(),
                    "storeId", String.valueOf(actor.storeIdOrNull())));
        }
    }

    public QrCodeResponse getQrCode(UUID bidId, String firebaseUid) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        // Le destinataire qui a confirmé le colis peut aussi le montrer au voyageur
        // (FLUTTER-7Y). Le QR n'identifie que le colis : la remise exige toujours
        // le code à 6 chiffres.
        boolean isSender = currentUser.getId().equals(bid.getSenderId());
        if (!isSender && !recipientLinkRepository.existsByBidIdAndRecipientUserIdAndStatus(
                bidId, currentUser.getId(), ReceptionLinkStatus.CONFIRMED)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.acces-interdit-a-ce-qr-code");
        }

        if (bid.getQrToken() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "qr-not-ready", "problem.qr-not-ready");
        }

        String scanUrl = appBaseUrl + "/api/v1/tracking/" + bidId + "/scan";
        // Colis payé au dépôt : le QR porte aussi le jeton secret du colis (paramètre « k », jamais servi ailleurs).
        // Le transporteur ne l'obtient qu'en scannant le QR du colis qu'on lui remet : c'est la preuve exigée au
        // dépôt, qui déclenche son paiement. La page publique ignore ce paramètre ; l'app lit toujours le colis dans
        // le chemin de l'URL.
        if (bid.getPayoutTrigger() == PayoutTrigger.DEPOSIT) {
            scanUrl += "?" + DEPOSIT_QR_TOKEN_PARAM + "=" + bid.getQrToken();
        }
        String qrBase64 = generateQrBase64(scanUrl);

        return new QrCodeResponse(bidId, scanUrl, qrBase64);
    }

    public TrackingSearchResponse searchByTrackingNumber(String trackingNumber, String firebaseUid) {
        String normalized = trackingNumber.trim().toUpperCase();
        BidEntity bid = bidRepository.findByTrackingNumber(normalized)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "tracking-not-found", "problem.tracking-not-found", String.valueOf(normalized)));

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        // Le numéro de suivi n'est pas un secret : sans contrôle de propriété, n'importe
        // qui pourrait lire le statut du colis et les instructions de retrait (adresse
        // physique). Seuls l'expéditeur et le voyageur qui transporte y ont droit.
        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        boolean isSender = bid.getSenderId().equals(currentUser.getId());
        // L'expéditeur lit tout : sa lecture ne dépend pas des droits du trajet.
        TrackingActorPolicy.ReadAccess access = isSender ? TrackingActorPolicy.ReadAccess.FULL
                : actorPolicy.readAccess(announcement, currentUser);
        if (access == TrackingActorPolicy.ReadAccess.NONE) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "tracking/forbidden", "problem.tracking-forbidden");
        }
        // Porteur et magasinier (point tranché 6) : l'étape et les lieux, jamais le paiement. La réponse ne porte
        // aucun nom de personne.
        boolean masked = access.masked();

        java.util.Optional<PaymentEntity> paymentOpt = paymentRepository.findByBidId(bid.getId());
        Messages m = messagesResolver.forRequest();

        String currentStep;
        String stepLabel;

        if (bid.getStatus() == BidStatus.REJECTED) {
            currentStep = "REJECTED";
            stepLabel = m.get("tracking.step.rejected");
        } else if (bid.getStatus() == BidStatus.CANCELLED) {
            currentStep = "CANCELLED";
            stepLabel = m.get("tracking.step.cancelled");
        } else if (bid.getStatus() == BidStatus.PENDING) {
            currentStep = "PENDING";
            stepLabel = m.get("tracking.step.pending");
        } else if (bid.getStatus() == BidStatus.PAYMENT_ESCROWED) {
            currentStep = "PAYMENT_ESCROWED";
            stepLabel = m.get("tracking.step.payment-escrowed");
        } else {
            // ACCEPTED — calcul de base depuis paiement/confirmation
            if (paymentOpt.isEmpty() || paymentOpt.get().getStatus() == PaymentStatus.PENDING) {
                currentStep = "ACCEPTED";
                stepLabel = m.get("tracking.step.accepted");
            } else if (paymentOpt.get().getStatus() == PaymentStatus.ESCROW && !bid.isVoyageurConfirmed()) {
                currentStep = "PAYMENT_SECURED";
                stepLabel = m.get("tracking.step.payment-secured");
            } else if (paymentOpt.get().getStatus() == PaymentStatus.ESCROW && bid.isVoyageurConfirmed()) {
                currentStep = "IN_TRANSIT";
                stepLabel = m.get("tracking.step.in-transit");
            } else {
                currentStep = "DELIVERED";
                stepLabel = m.get("tracking.step.delivered");
            }

            // Priorité aux scans réels — ils reflètent l'état physique du colis
            List<TrackingEventEntity> events =
                    trackingEventRepository.findByBidIdOrderByScannedAtAsc(bid.getId());
            boolean hasArrivee = events.stream()
                    .anyMatch(e -> e.getEventType() == TrackingEventType.ARRIVEE);
            boolean hasStoreArrival = events.stream()
                    .anyMatch(e -> e.getEventType() == TrackingEventType.STORE_ARRIVAL);
            boolean hasTransit = events.stream()
                    .anyMatch(e -> e.getEventType() == TrackingEventType.TRANSIT);
            boolean hasDepart = events.stream()
                    .anyMatch(e -> e.getEventType() == TrackingEventType.DEPART);

            if (hasArrivee) {
                currentStep = "DELIVERED";
                stepLabel = m.get("tracking.step.delivery-confirmed");
            } else if (hasStoreArrival) {
                // Passage 3 : étape historique IN_TRANSIT pour les apps installées (point tranché 7), libellé du
                // magasin d'arrivée.
                currentStep = "IN_TRANSIT";
                stepLabel = storeArrivalLabel(m, actorPolicy.arrivalStoreName(announcement));
            } else if (hasTransit) {
                // Trajet avec magasin de départ (spec §6) : le TRANSIT est la remise au voyageur.
                currentStep = "IN_TRANSIT";
                stepLabel = m.get(actorPolicy.departureStoreName(announcement) != null
                        ? "tracking.step.in-transit-store" : "tracking.step.in-transit");
            } else if (hasDepart) {
                // Trajet avec magasin de départ : le DEPART est la réception au magasin.
                String departureStore = actorPolicy.departureStoreName(announcement);
                currentStep = "DEPARTED";
                // Bateau : le colis est déposé à l'entrepôt, il n'est pas remis au voyageur.
                stepLabel = departureStore != null ? m.get("tracking.step.departed-store", departureStore)
                        : m.get(announcement.getTransportMode() == TransportMode.BOAT
                        ? "tracking.step.departed-boat" : "tracking.step.departed");
            }
        }

        String paymentStatus = masked ? null : paymentOpt.map(p -> p.getStatus().name()).orElse("NONE");

        return new TrackingSearchResponse(
                bid.getTrackingNumber(),
                bid.getId(),
                announcement.getDepartureCity(),
                announcement.getArrivalCity(),
                currentStep,
                stepLabel,
                paymentStatus,
                announcement.getArrivalInstructions(),
                announcement.getTransportMode() != null ? announcement.getTransportMode().name() : null,
                (bid.getPayoutTrigger() != null ? bid.getPayoutTrigger() : PayoutTrigger.DELIVERY).name()
        );
    }

    @Transactional
    public TrackingEventResponse processScan(QrScanRequest request, String firebaseUid) {
        return recordScan(request, firebaseUid).event();
    }

    /**
     * Résultat d'un scan : l'étape enregistrée, et si elle vient d'être créée ({@code created})
     * ou si elle l'était déjà (rejeu idempotent d'un DEPART, aucun effet relancé).
     */
    public record ScanOutcome(TrackingEventResponse event, boolean created) {
    }

    /**
     * Enregistre un scan. Un DEPART déjà enregistré pour ce colis est idempotent : l'étape
     * existante est renvoyée, sans nouvel insert, ni code de confirmation, ni audit, ni
     * notification (FLUTTER-JV, YADONY-BACK-STAGING-8 : l'app envoyait le même scan deux fois
     * à 0,5 s d'écart, envoi direct + file hors ligne, et le second heurtait l'index unique
     * uq_tracking_one_depart_per_bid en 500).
     */
    @Transactional
    public ScanOutcome recordScan(QrScanRequest request, String firebaseUid) {
        // Verrou du colis : deux scans simultanés du même colis se sérialisent. Le second
        // attend le commit du premier, puis voit son DEPART et le renvoie tel quel.
        bidRepository.lockForUpdate(request.bidId());
        BidEntity bid = bidRepository.findById(request.bidId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        UserEntity traveler = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        TrackingActorPolicy.ScanActor actor = assertCanScan(announcement, traveler, TrackingSide.of(request.eventType()),
                "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");

        return applyScan(bid, announcement, traveler, actor, request, null);
    }

    /**
     * Passage 2 en lot (spec §6), un colis du trajet : le TRANSIT de {@link #recordScan}, mêmes contrôles et mêmes
     * effets (étape, audit SCAN_TRANSIT, passage IN_TRANSIT, {@link ParcelInTransitEvent}). L'appelant
     * ({@link TripParcelBatch}, dans sa transaction) a vérifié le droit de l'auteur du côté du départ et verrouillé
     * les colis du trajet AVANT de les charger. Un colis déjà en route ne reçoit rien ({@code ALREADY_DONE}, même sans
     * magasin de départ : le lot ne crée pas d'escale) ; un colis pas encore reçu ou déjà arrivé est laissé
     * ({@code SKIPPED}). Réservé au paquet : il fait confiance au {@code actor} reçu, déjà contrôlé par l'appelant.
     */
    BatchOutcome handOverToCarrier(BidEntity bid, AnnouncementEntity announcement, UserEntity actorUser,
                                   TrackingActorPolicy.ScanActor actor, LocalDateTime offlineTimestamp) {
        if (bid.getStatus() == BidStatus.IN_TRANSIT) {
            return BatchOutcome.ALREADY_DONE;
        }
        if (bid.getStatus() != BidStatus.HANDED_OVER) {
            return BatchOutcome.SKIPPED;
        }
        QrScanRequest transit = new QrScanRequest(bid.getId(), TrackingEventType.TRANSIT, null, null, null, null,
                offlineTimestamp, null, null, null);
        return applyScan(bid, announcement, actorUser, actor, transit, null).created()
                ? BatchOutcome.DONE : BatchOutcome.ALREADY_DONE;
    }

    /**
     * Heure hors ligne plus de 5 minutes dans le futur : 422 {@code invalid-timestamp}, avec la trace
     * {@code FRAUD_FUTURE_TIMESTAMP} sur {@code entityId} (colis, ou trajet pour un lot).
     */
    void assertOfflineTimestampNotFuture(LocalDateTime offlineTimestamp, UUID entityId, UUID actorId) {
        if (offlineTimestamp != null
                && offlineTimestamp.isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5))) {
            // 5-minute tolerance accounts for typical client clock skew while still
            // rejecting clearly fraudulent backdating attempts.
            auditService.log("TRACKING_EVENT", entityId, "FRAUD_FUTURE_TIMESTAMP",
                    actorId, Map.of("offlineTimestamp", offlineTimestamp.toString()));
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-timestamp", "problem.invalid-timestamp");
        }
    }

    /**
     * Le scan, colis verrouillé et droit de l'auteur vérifiés ({@code actor}). {@code batchArrivals} : colis passés
     * ARRIVED par un lot « Je suis arrivé », dont les événements partent une fois pour le trajet
     * ({@link #publishBatchArrivals}) ; {@code null} pour un scan unitaire.
     */
    private ScanOutcome applyScan(BidEntity bid, AnnouncementEntity announcement, UserEntity traveler,
                                  TrackingActorPolicy.ScanActor actor, QrScanRequest request,
                                  List<BidEntity> batchArrivals) {
        StepContext labels = stepContext(announcement);

        // Un DEPART ne s'enregistre qu'une fois par colis (index unique V48). Le rejeu du
        // même scan par le même voyageur, même après la suite du parcours, renvoie l'étape
        // existante : le code de confirmation déjà généré reste intact.
        if (request.eventType() == TrackingEventType.DEPART) {
            Optional<TrackingEventEntity> recorded = trackingEventRepository
                    .findFirstByBidIdAndEventTypeOrderByScannedAtAsc(bid.getId(), TrackingEventType.DEPART);
            if (recorded.isPresent()) {
                log.info("Scan DEPART déjà enregistré pour le colis {}, rejeu idempotent", bid.getId());
                return new ScanOutcome(toEventResponse(recorded.get(), null, labels), false);
            }
        }

        // Point tranché 5 : sur un trajet avec magasin de départ, la remise au voyageur (TRANSIT, passage 2) ne
        // compte qu'une fois ; un second TRANSIT renvoie l'étape existante, sans ligne, audit ni événement. Sans
        // magasin de départ, le TRANSIT reste répétable (escales).
        if (request.eventType() == TrackingEventType.TRANSIT && actorPolicy.usesDepartureStore(announcement)) {
            Optional<TrackingEventEntity> recorded = trackingEventRepository
                    .findFirstByBidIdAndEventTypeOrderByScannedAtAsc(bid.getId(), TrackingEventType.TRANSIT);
            if (recorded.isPresent()) {
                log.info("Scan TRANSIT déjà enregistré pour le colis {} (trajet avec magasin), rejeu idempotent",
                        bid.getId());
                return new ScanOutcome(toEventResponse(recorded.get(), null, labels), false);
            }
        }

        // Passage 3 (spec §6, point tranché 3) : une arrivée au magasin par colis (index unique V412). Un second scan
        // renvoie l'étape existante, avec son auteur et son heure (écran 28 « Colis déjà reçu »), sans rien créer.
        boolean storeArrival = request.eventType() == TrackingEventType.STORE_ARRIVAL;
        if (storeArrival) {
            Optional<TrackingEventEntity> recorded = trackingEventRepository
                    .findFirstByBidIdAndEventTypeOrderByScannedAtAsc(bid.getId(), TrackingEventType.STORE_ARRIVAL);
            if (recorded.isPresent()) {
                log.info("Arrivée au magasin déjà enregistrée pour le colis {}, rejeu idempotent", bid.getId());
                return new ScanOutcome(toEventResponse(recorded.get(), null, labels,
                        storeArrivalActorName(recorded.get(), actor)), false);
            }
            if (!actorPolicy.usesArrivalStore(announcement)) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, NO_ARRIVAL_STORE,
                        "problem.no-arrival-store");
            }
            if (bid.getStatus() == BidStatus.ACCEPTED) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, BID_NOT_DEPARTED,
                        "problem.bid-not-departed");
            }
        }

        // Un colis déjà marqué arrivé par « mark-arrived » peut encore être reçu au magasin d'arrivée : l'étape est
        // enregistrée, sans toucher au statut ni relancer le push d'arrivée.
        boolean arrivedWithoutStoreScan = storeArrival && bid.getStatus() == BidStatus.ARRIVED;
        if (bid.getStatus() != BidStatus.ACCEPTED
                && bid.getStatus() != BidStatus.HANDED_OVER
                && bid.getStatus() != BidStatus.IN_TRANSIT
                && !arrivedWithoutStoreScan) {
            reportLateHandoverIfAny(bid, request, traveler);
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-accepted", "problem.bid-not-accepted.ce-colis-n-est-pas-dans-un-etat");
        }

        if (bid.getQrToken() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "qr-not-ready", "problem.qr-not-ready.le-qr-code-n-est-pas-encore-disponible");
        }

        if (request.eventType() == TrackingEventType.ARRIVEE) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "use-confirm-delivery", "problem.use-confirm-delivery");
        }

        assertOfflineTimestampNotFuture(request.offlineTimestamp(), bid.getId(), traveler.getId());

        if (request.eventType() == TrackingEventType.DEPART) {
            assertTrackingNumberOnDepart(bid, request.trackingNumber(), request.scanMethod());
            assertHandoverNotBlocked(bid);
        }

        String photoKey = validatedPhotoKey(bid, request.photoUrl());

        // Colis payé au dépôt : le transporteur est payé à ce scan, sans retour possible. Il ne peut pas le
        // déclencher seul : il prouve qu'il a le colis en main (jeton secret du QR du colis) et le photographie
        // (photo réellement téléversée par lui pour ce colis). Contrôlé avant toute écriture.
        if (request.eventType() == TrackingEventType.DEPART && bid.getStatus() == BidStatus.ACCEPTED
                && bid.getPayoutTrigger() == PayoutTrigger.DEPOSIT) {
            assertDepositProof(bid, request.qrToken());
            assertDepositPhoto(bid, traveler, photoKey);
        }

        // Le scan TRANSIT est facultatif, le DEPART ne l'est pas : c'est lui qui
        // génère le code de confirmation du destinataire. Un TRANSIT scanné avant
        // tout DEPART sautait cette génération et laissait la livraison
        // inconfirmable (code-not-generated).
        if (request.eventType() == TrackingEventType.TRANSIT && bid.getStatus() == BidStatus.ACCEPTED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "depart-required", "problem.depart-required");
        }

        TrackingEventEntity event = new TrackingEventEntity();
        event.setBidId(bid.getId());
        event.setEventType(request.eventType());
        event.setScannedAt(LocalDateTime.now(ZoneOffset.UTC));
        event.setGpsLat(request.gpsLat());
        event.setGpsLon(request.gpsLon());
        event.setGpsLabel(cleanGpsLabel(request.gpsLabel()));
        event.setPhotoUrl(photoKey);
        event.setScanMethod(request.scanMethod());
        event.setActorId(actor.actorId());
        event.setStoreId(actor.storeIdOrNull());
        if (request.offlineTimestamp() != null) {
            event.setOfflineTimestamp(request.offlineTimestamp());
            event.setSyncedAt(LocalDateTime.now(ZoneOffset.UTC));
        }
        trackingEventRepository.save(event);
        // Insert immédiat : une violation d'unicité éclate ici, avant le moindre effet
        // (audit, code, notification), et annule toute la transaction.
        trackingEventRepository.flush();

        auditService.log("TRACKING_EVENT", event.getId(), "SCAN_" + request.eventType(),
                traveler.getId(), Map.of(
                        "bidId", bid.getId().toString(),
                        "eventType", request.eventType().name(),
                        "offline", String.valueOf(request.offlineTimestamp() != null)));

        auditDelegatedScan(announcement, actor, bid, request.eventType());

        if (request.eventType() == TrackingEventType.DEPART && bid.getStatus() == BidStatus.ACCEPTED) {
            bid.setStatus(BidStatus.HANDED_OVER);
            HandoverScan handover = new HandoverScan(bid.getId(), traveler.getId(), event.getId(),
                    scanMethodName(event), photoKey, event.getOfflineTimestamp(),
                    request.gpsLat(), request.gpsLon());
            handoverBlockers.forEach(blocker -> blocker.onHandover(handover));
            if (bid.getConfirmationCode() == null) {
                String code = com.yadony.api.matching.PickupCodes.newCode();
                bid.setConfirmationCode(code);
                bid.setConfirmationCodeAttempts(0);
                bid.setConfirmationCodeExpiry(computeCodeExpiry(announcement));
                // Variante selon le destinataire : nom saisi, sans nom, ou l'expéditeur lui-même.
                boolean recipientIsSender = com.yadony.api.matching.RecipientIsSender.resolve(
                        bid, userRepository.findById(bid.getSenderId()).orElse(null), firebaseContact);
                // Trajet avec magasin de départ : ce DEPART est la réception au magasin, pas la remise au voyageur.
                boolean atDepartureStore = actorPolicy.usesDepartureStore(announcement);
                var senderMessages = notificationDispatcher.messagesFor(bid.getSenderId());
                var text = atDepartureStore
                        ? com.yadony.api.notifications.NotificationTexts.confirmationCodeReadyAtStore(senderMessages,
                                bid.getRecipientName(), recipientIsSender, actorPolicy.usesArrivalStore(announcement))
                        : com.yadony.api.notifications.NotificationTexts.confirmationCodeReady(senderMessages,
                                bid.getRecipientName(), recipientIsSender);
                notificationDispatcher.notifyUser(
                        bid.getSenderId(),
                        text.title(),
                        text.body(),
                        Map.of("type", "CONFIRMATION_CODE_READY", "bidId", bid.getId().toString()));
                auditService.log("TRACKING_CONFIRMATION_CODE", bid.getId(), "CODE_GENERATED",
                        traveler.getId(), Map.of("bidId", bid.getId().toString()));
                // Le destinataire qui suit le colis dans l'app voit désormais son code.
                eventPublisher.publishEvent(new ParcelDepartedEvent(bid.getId(), atDepartureStore));
            }
            // Colis payé au dépôt : DEPART créé + passage HANDED_OVER = dépôt chez le transporteur, une
            // seule fois (un rejeu est renvoyé plus haut sans arriver ici). Hors du bloc du code de
            // retrait : un code déjà présent ne doit pas retenir le versement. payments verse après le
            // commit du scan, jamais dans cette transaction.
            if (bid.getPayoutTrigger() == PayoutTrigger.DEPOSIT) {
                auditService.log("BID", bid.getId(), "PARCEL_DEPOSITED", traveler.getId(), Map.of(
                        "bidId", bid.getId().toString(),
                        "trackingEventId", String.valueOf(event.getId()),
                        "offline", String.valueOf(request.offlineTimestamp() != null)));
                eventPublisher.publishEvent(new ParcelDepositedEvent(bid.getId(), bid.getSenderId(), announcement.getTravelerId()));
            }
            bidRepository.save(bid);
        }

        if (request.eventType() == TrackingEventType.TRANSIT && bid.getStatus() == BidStatus.HANDED_OVER) {
            bid.setStatus(BidStatus.IN_TRANSIT);
            bidRepository.save(bid);
            // Le trajet est parti : plus aucune nouvelle demande (FLUTTER-AE).
            eventPublisher.publishEvent(new ParcelInTransitEvent(bid.getId(), bid.getAnnouncementId()));
        }

        if (storeArrival) {
            recordStoreArrivalEffects(bid, announcement, event, arrivedWithoutStoreScan, batchArrivals);
            return new ScanOutcome(toEventResponse(event, null, labels, storeArrivalActorName(event, actor)), true);
        }

        return new ScanOutcome(toEventResponse(event, null, labels), true);
    }

    /**
     * Effets d'une arrivée au magasin (point tranché 3), colis par colis : le colis passe ARRIVED avec son
     * {@code arrivedAt} (départ du délai d'absence du destinataire) et son expéditeur reçoit le push d'arrivée
     * existant ({@link TripArrivedEvent} avec ce seul colis). Le trajet, lui, est traité une fois par {@code matching/}
     * ({@link StoreArrivalRecordedEvent} : instructions du magasin si vides, fermeture aux nouveaux colis). Un colis
     * déjà ARRIVED (« mark-arrived ») ne reçoit ni nouveau statut ni second push. Dans un lot ({@code batchArrivals}
     * non nul), les événements attendent la fin du lot ({@link #publishBatchArrivals}).
     */
    private void recordStoreArrivalEffects(BidEntity bid, AnnouncementEntity announcement, TrackingEventEntity event,
                                           boolean alreadyArrived, List<BidEntity> batchArrivals) {
        if (!alreadyArrived) {
            bid.setStatus(BidStatus.ARRIVED);
            bid.setArrivedAt(event.getScannedAt());
            bidRepository.save(bid);
            if (batchArrivals != null) {
                batchArrivals.add(bid);
                return;
            }
            boolean recipientIsSender = com.yadony.api.matching.RecipientIsSender.resolve(
                    bid, userRepository.findById(bid.getSenderId()).orElse(null), firebaseContact);
            eventPublisher.publishEvent(new TripArrivedEvent(announcement.getId(), List.of(
                    new TripArrivedEvent.BidTarget(bid.getId(), bid.getSenderId(), bid.getRecipientName(),
                            recipientIsSender))));
        }
        eventPublisher.publishEvent(new StoreArrivalRecordedEvent(announcement.getId(), bid.getId(),
                event.getStoreId(), event.getActorId()));
    }

    /**
     * Auteur d'une arrivée au magasin en prénom + initiale, pour l'écran « Colis déjà reçu » ; jamais pour le
     * porteur (aucun nom de personne, spec §8), ni pour une étape sans auteur connu.
     */
    private String storeArrivalActorName(TrackingEventEntity event, TrackingActorPolicy.ScanActor reader) {
        if (reader.kind() == TrackingActorPolicy.ActorKind.CARRIER || event.getActorId() == null) {
            return null;
        }
        return userRepository.findById(event.getActorId()).map(UserEntity::publicDisplayName).orElse(null);
    }

    /**
     * « Je suis arrivé » avec magasin d'arrivée, un colis du trajet : le {@code STORE_ARRIVAL} de {@link #recordScan},
     * mêmes contrôles et mêmes effets, sauf les événements, regroupés dans {@code batchArrivals} puis publiés une fois
     * pour le lot ({@link #publishBatchArrivals}). L'appelant ({@link TripParcelBatch}, dans sa transaction) a
     * verrouillé les colis du trajet et vérifié le droit de l'auteur du côté de l'arrivée. Un colis déjà arrivé ne
     * reçoit rien ({@code ALREADY_DONE}) ; un colis pas encore parti ou déjà livré est laissé ({@code SKIPPED}).
     * Réservé au paquet.
     */
    BatchOutcome receiveAtArrivalStore(BidEntity bid, AnnouncementEntity announcement, UserEntity actorUser,
                                       TrackingActorPolicy.ScanActor actor, LocalDateTime offlineTimestamp,
                                       List<BidEntity> batchArrivals) {
        if (bid.getStatus() == BidStatus.ARRIVED) {
            return BatchOutcome.ALREADY_DONE;
        }
        if (bid.getStatus() != BidStatus.HANDED_OVER && bid.getStatus() != BidStatus.IN_TRANSIT) {
            return BatchOutcome.SKIPPED;
        }
        QrScanRequest arrival = new QrScanRequest(bid.getId(), TrackingEventType.STORE_ARRIVAL, null, null, null,
                null, offlineTimestamp, null, null, null);
        return applyScan(bid, announcement, actorUser, actor, arrival, batchArrivals).created()
                ? BatchOutcome.DONE : BatchOutcome.ALREADY_DONE;
    }

    /**
     * Événements d'un lot « Je suis arrivé » : UN {@link TripArrivedEvent} avec tous les colis passés ARRIVED (comme
     * {@code markArrived} : chaque expéditeur reçoit le même push que pour un scan unitaire) et UN
     * {@link StoreArrivalRecordedEvent} pour le trajet (premier colis du lot). Expéditeurs lus en une requête.
     */
    void publishBatchArrivals(AnnouncementEntity announcement, TrackingActorPolicy.ScanActor actor,
                              List<BidEntity> arrived) {
        if (arrived.isEmpty()) {
            return;
        }
        Map<UUID, UserEntity> senders = userRepository.findAllById(arrived.stream().map(BidEntity::getSenderId)
                        .distinct().toList()).stream()
                .collect(Collectors.toMap(UserEntity::getId, u -> u, (a, b) -> a));
        List<TripArrivedEvent.BidTarget> targets = arrived.stream()
                .map(b -> new TripArrivedEvent.BidTarget(b.getId(), b.getSenderId(), b.getRecipientName(),
                        com.yadony.api.matching.RecipientIsSender.resolve(b, senders.get(b.getSenderId()),
                                firebaseContact)))
                .toList();
        eventPublisher.publishEvent(new TripArrivedEvent(announcement.getId(), targets));
        eventPublisher.publishEvent(new StoreArrivalRecordedEvent(announcement.getId(), arrived.get(0).getId(),
                actor.storeIdOrNull(), actor.actorId()));
    }

    /**
     * Scan de remise hors ligne rejoué sur un colis déjà tranché « non remis » alors que le scan se
     * dit antérieur à la décision : absence de l'expéditeur confirmée ({@code CANCELLED} +
     * {@code SENDER_NO_SHOW}, l'échéance de 24 h passée pendant que le téléphone était hors ligne),
     * remise espèces non confirmée ({@code CANCELLED} + {@code HANDOVER_NOT_CONFIRMED}) ou voyageur
     * déclaré absent ({@code NO_SHOW}). L'heure hors ligne est DÉCLARÉE PAR LE CLIENT : on ne signale
     * que si le scan passe les mêmes contrôles qu'un DEPART normal (le voyageur du colis, déjà vérifié
     * par l'appelant ; QR généré ; heure ni future ni antérieure au colis ; numéro de suivi juste s'il
     * est saisi ou exigé ; photo valide si envoyée). Sinon : aucune alerte, le 422 suit. Aucune
     * écriture métier ici : {@link LateHandoverScanEvent} lève une alerte admin et un audit (commités
     * à part, la transaction du scan est annulée par le 422, gardé pour l'appelant).
     */
    private void reportLateHandoverIfAny(BidEntity bid, QrScanRequest request, UserEntity traveler) {
        LocalDateTime offline = request.offlineTimestamp();
        if (request.eventType() != TrackingEventType.DEPART || offline == null) {
            return;
        }
        LocalDateTime decidedAt = null;
        if (bid.getStatus() == BidStatus.CANCELLED
                && (BidEntity.REJECTION_SENDER_NO_SHOW.equals(bid.getRejectionReason())
                    || com.yadony.api.matching.NoShowService.HANDOVER_NOT_CONFIRMED_REASON.equals(bid.getRejectionReason()))) {
            decidedAt = bid.getCancelledAt();
        } else if (bid.getStatus() == BidStatus.NO_SHOW) {
            decidedAt = bid.getNoShowAt();
        }
        if (decidedAt == null || !offline.isBefore(decidedAt)) {
            return;
        }
        if (!passesNormalDepartChecks(bid, request)) {
            log.info("Scan de remise hors ligne tardif du colis {} sans preuve valide : aucune alerte", bid.getId());
            return;
        }
        boolean numberVerified = request.trackingNumber() != null && !request.trackingNumber().isBlank();
        // Le signalement ne doit jamais changer la réponse : l'appelant lève toujours son 422.
        try {
            eventPublisher.publishEvent(new LateHandoverScanEvent(bid.getId(), traveler.getId(), bid.getStatus().name(),
                    bid.getRejectionReason(), decidedAt, offline,
                    request.scanMethod() != null ? request.scanMethod().name() : null,
                    validatedPhotoKey(bid, request.photoUrl()),
                    numberVerified, numberVerified ? "TRACKING_NUMBER" : "NONE"));
        } catch (RuntimeException e) {
            log.error("Signalement de la remise hors ligne tardive du colis {} en échec", bid.getId(), e);
        }
    }

    /** Contrôles du DEPART normal, sans effet de bord (ni audit, ni écriture). */
    private boolean passesNormalDepartChecks(BidEntity bid, QrScanRequest request) {
        LocalDateTime offline = request.offlineTimestamp();
        if (bid.getQrToken() == null
                || offline.isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5))
                || (bid.getCreatedAt() != null && offline.isBefore(bid.getCreatedAt()))) {
            return false;
        }
        try {
            assertTrackingNumberOnDepart(bid, request.trackingNumber(), request.scanMethod());
            validatedPhotoKey(bid, request.photoUrl());
            return true;
        } catch (YadonyBusinessException e) {
            return false;
        }
    }

    /**
     * Relecture, dans une transaction neuve, du DEPART qu'une requête concurrente vient de
     * commiter (filet de {@code TrackingController} quand l'insert heurte l'index unique).
     * Mêmes gardes que le scan : seul le voyageur de l'annonce y accède.
     */
    public TrackingEventResponse findRecordedDepart(UUID bidId, String firebaseUid) {
        return findRecordedStep(bidId, TrackingEventType.DEPART, firebaseUid);
    }

    /**
     * Comme {@link #findRecordedDepart}, pour l'étape unique par colis {@code type} (DEPART ou STORE_ARRIVAL), avec
     * le contrôle du droit du côté de cette étape.
     */
    public TrackingEventResponse findRecordedStep(UUID bidId, TrackingEventType type, String firebaseUid) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        UserEntity traveler = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));
        TrackingActorPolicy.ScanActor actor = assertCanScan(announcement, traveler, TrackingSide.of(type),
                "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");
        return trackingEventRepository
                .findFirstByBidIdAndEventTypeOrderByScannedAtAsc(bidId, type)
                .map(e -> toEventResponse(e, null, stepContext(announcement),
                        type == TrackingEventType.STORE_ARRIVAL ? storeArrivalActorName(e, actor) : null))
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.CONFLICT, "scan-already-recorded", "problem.scan-already-recorded"));
    }

    @Transactional(readOnly = true)
    public List<TrackingEventResponse> getEvents(UUID bidId, String firebaseUid) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        boolean isSender = currentUser.getId().equals(bid.getSenderId());
        // Porteur et magasinier lisent les étapes : elles ne portent ni nom, ni téléphone, ni montant. L'expéditeur
        // lit tout, sans regarder les droits du trajet.
        TrackingActorPolicy.Reading reading = isSender
                ? new TrackingActorPolicy.Reading(TrackingActorPolicy.ReadAccess.FULL, null)
                : actorPolicy.reading(announcement, currentUser);
        boolean isTraveler = reading.access() != TrackingActorPolicy.ReadAccess.NONE;
        // Le destinataire qui a confirmé le colis dans l'app suit aussi ses étapes (lecture seule).
        boolean isConfirmedRecipient = !isSender && !isTraveler
                && recipientLinkRepository.existsByBidIdAndRecipientUserIdAndStatus(
                        bidId, currentUser.getId(), ReceptionLinkStatus.CONFIRMED);
        if (!isSender && !isTraveler && !isConfirmedRecipient) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.acces-interdit-a-ces-evenements-de-tracking");
        }

        StepContext labels = stepContext(announcement);
        // Magasinier (revue finale, point 3) : GPS et photo des seules étapes de son magasin ; jamais ceux de la
        // remise au destinataire ni de l'autre magasin. Créateur, porteur, expéditeur et destinataire : inchangé.
        Set<UUID> placeScope = reading.access().showsSenderInitials() ? reading.placeScope() : null;
        return trackingEventRepository.findByBidIdOrderByScannedAtAsc(bidId).stream()
                .map(e -> placeScope == null || (e.getStoreId() != null && placeScope.contains(e.getStoreId()))
                        ? toEventResponse(e, resolvePhotoUrl(e.getPhotoUrl()), labels)
                        : withoutPlace(toEventResponse(e, null, labels)))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<TripScanHistoryEntryDto> getTripScanHistory(UUID announcementId, String firebaseUid) {
        AnnouncementEntity announcement = announcementRepository.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        TrackingActorPolicy.ReadAccess access = actorPolicy.readAccess(announcement, currentUser);
        if (access == TrackingActorPolicy.ReadAccess.NONE) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.acces-interdit-a-l-historique-de-ce-trajet");
        }
        // Lecture masquée (spec §8, relecture tour 1) : le destinataire en prénom + initiale pour le magasinier
        // d'arrivée seulement ; ni le porteur ni le magasinier de départ ne voient son nom.
        boolean masked = access.masked();
        boolean recipientInitials = access.showsRecipientInitials();

        List<BidEntity> bids = bidRepository.findByAnnouncementId(announcementId);
        if (bids.isEmpty()) {
            return List.of();
        }
        Map<UUID, BidEntity> bidsById = bids.stream()
                .collect(Collectors.toMap(BidEntity::getId, bid -> bid));
        List<UUID> bidIds = new java.util.ArrayList<>(bidsById.keySet());
        // Destinataire qui a refusé le colis ou s'en est retiré : son nom n'est plus montré
        // au voyageur, comme dans le détail du colis (BidService.toResponse).
        java.util.Set<UUID> recipientHidden = recipientLinkRepository.findByBidIdIn(bidIds).stream()
                .filter(l -> l.getStatus().hidesRecipientFromTraveler())
                .map(com.yadony.api.matching.reception.BidRecipientLinkEntity::getBidId)
                .collect(Collectors.toSet());

        return trackingEventRepository.findByBidIdInOrderByScannedAtDesc(bidIds).stream()
                .map(event -> {
                    BidEntity bid = bidsById.get(event.getBidId());
                    String recipientName = bid != null && !recipientHidden.contains(bid.getId())
                            ? bid.getRecipientName() : null;
                    if (masked && recipientName != null) {
                        recipientName = recipientInitials
                                ? com.yadony.api.common.PublicNameFormatter.shortName(recipientName) : null;
                    }
                    return new TripScanHistoryEntryDto(
                            bid != null ? bid.getTrackingNumber() : null,
                            recipientName,
                            // Anciens clients : TRANSIT pour une arrivée au magasin (point tranché 7).
                            event.getEventType().legacyName(),
                            event.getScannedAt(),
                            scanMethodName(event));
                })
                .toList();
    }

    /**
     * Ce qu'il faut pour nommer les étapes d'un colis : mode du trajet, nom du magasin de départ ({@code null} sans
     * magasin ou drapeau éteint) et langue de la requête.
     */
    private record StepContext(TransportMode mode, String departureStoreName, String arrivalStoreName,
                               Messages messages) {

        String label(TrackingEventType type) {
            return switch (type) {
                case DEPART -> departureStoreName != null
                        ? messages.get("tracking.event.depart-store", departureStoreName)
                        : messages.get(mode == TransportMode.BOAT ? "tracking.event.depart-boat" : "tracking.event.depart");
                case TRANSIT -> messages.get(departureStoreName != null
                        ? "tracking.event.transit-store" : "tracking.event.transit");
                case ARRIVEE -> messages.get("tracking.event.arrivee");
                case STORE_ARRIVAL -> storeArrivalLabel(messages, arrivalStoreName);
            };
        }
    }

    private StepContext stepContext(AnnouncementEntity announcement) {
        return new StepContext(announcement.getTransportMode(), actorPolicy.departureStoreName(announcement),
                actorPolicy.arrivalStoreName(announcement), messagesResolver.forRequest());
    }

    /** « Arrivé au magasin · … », ou « Arrivé au magasin » quand le nom est inconnu (drapeau éteint, magasin absent). */
    private static String storeArrivalLabel(Messages messages, String arrivalStoreName) {
        return arrivalStoreName != null ? messages.get("tracking.event.store-arrival", arrivalStoreName)
                : messages.get("tracking.event.store-arrival-neutral");
    }

    /**
     * {@code eventType} reste la valeur historique lue par les apps installées ; {@code step} porte le vrai type et
     * {@code stepLabel} son libellé dans la langue de la requête (spec §6, point tranché 7).
     */
    private TrackingEventResponse toEventResponse(TrackingEventEntity e, String resolvedPhotoUrl, StepContext labels) {
        return toEventResponse(e, resolvedPhotoUrl, labels, null);
    }

    private TrackingEventResponse toEventResponse(TrackingEventEntity e, String resolvedPhotoUrl, StepContext labels,
                                                  String actorName) {
        return new TrackingEventResponse(
                e.getId(), e.getBidId(), e.getEventType().legacyName(),
                e.getScannedAt(), e.getGpsLat(), e.getGpsLon(), e.getGpsLabel(),
                resolvedPhotoUrl != null ? resolvedPhotoUrl : e.getPhotoUrl(),
                e.getOfflineTimestamp(), e.getCreatedAt(), scanMethodName(e),
                e.getPhotoPurgedAt() != null,
                e.getEventType().name(), labels.label(e.getEventType()), actorName);
    }

    /** La même étape sans son lieu : ni GPS, ni libellé de lieu, ni photo. */
    private static TrackingEventResponse withoutPlace(TrackingEventResponse r) {
        return new TrackingEventResponse(r.id(), r.bidId(), r.eventType(), r.scannedAt(), null, null, null, null,
                r.offlineTimestamp(), r.createdAt(), r.scanMethod(), r.photoPurged(), r.step(), r.stepLabel(),
                r.actorName());
    }

    private static String scanMethodName(TrackingEventEntity e) {
        return e.getScanMethod() != null ? e.getScanMethod().name() : null;
    }

    /**
     * Une demande en cours sur le colis retient la remise : déclaration d'absence de l'expéditeur
     * contestée ou confirmée (une déclaration encore en attente est levée par ce scan une fois la
     * remise enregistrée, {@link HandoverBlocker#onHandover}), supplément de prix en attente de l'expéditeur,
     * modification du colis en attente du voyageur ou d'un paiement. Tous les {@link HandoverBlocker} sont consultés, dans l'ordre
     * ({@code @Order}), jusqu'au premier qui bloque. Sous le verrou du colis, que la création d'un
     * supplément, d'une modification ou d'une déclaration d'absence prend aussi : aucune course entre
     * elles. Le 409 n'est pas définitif pour l'app : un scan hors ligne reste en file et se rejoue
     * plus tard. Seul un colis ACCEPTED est concerné : TRANSIT et livraison ne passent jamais ici.
     */
    private void assertHandoverNotBlocked(BidEntity bid) {
        if (bid.getStatus() != BidStatus.ACCEPTED) {
            return;
        }
        for (HandoverBlocker blocker : handoverBlockers) {
            Optional<String> code = blocker.blockingCode(bid.getId());
            if (code.isPresent()) {
                log.info("Scan DEPART du colis {} refusé : {}", bid.getId(), code.get());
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
     * La photo envoyée par le client doit être une clé S3 interne du bid
     * (tracking/{bidId}/...). Les URL absolues sont refusées : elles seraient
     * affichées telles quelles sur la page publique du destinataire.
     */
    private String validatedPhotoKey(BidEntity bid, String photoKey) {
        if (photoKey == null || photoKey.isBlank()) return null;
        String expectedPrefix = "tracking/" + bid.getId() + "/";
        if (photoKey.startsWith("http://") || photoKey.startsWith("https://")
                || photoKey.contains("..")
                || !photoKey.startsWith(expectedPrefix)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-url", "problem.invalid-photo-url.l-url-de-la-photo-doit-etre-une");
        }
        return photoKey;
    }

    /**
     * Preuve que le transporteur a le colis en main : le jeton secret du colis ({@code bids.qr_token}), porté par le
     * QR que l'expéditeur colle ou présente (paramètre {@value #DEPOSIT_QR_TOKEN_PARAM}) et jamais servi par l'API au
     * transporteur. Le numéro de suivi n'en est pas une (lisible sur la page publique du colis, que le transporteur
     * ouvre avec l'identifiant qu'il connaît), ni l'identifiant du colis. Absent ou faux : 422
     * {@code boat-deposit-qr-required}, sans dire lequel. Comparaison en temps constant.
     */
    private void assertDepositProof(BidEntity bid, String providedToken) {
        String expected = bid.getQrToken();
        boolean valid = expected != null && providedToken != null && java.security.MessageDigest.isEqual(
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                providedToken.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (!valid) {
            log.warn("Dépôt du colis {} refusé : jeton du QR {}", bid.getId(),
                    providedToken == null || providedToken.isBlank() ? "absent" : "faux");
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "boat-deposit-qr-required", "problem.boat-deposit-qr-required");
        }
    }

    /**
     * Photo du colis déposé : une clé du colis ({@link #validatedPhotoKey}) ne suffit pas, l'objet doit avoir été
     * réellement téléversé pour CE colis par CE transporteur ({@code media_uploads}, inscrit par
     * {@code StorageService.storeImage} via {@code POST /storage/upload/tracking}, taille écrite après l'envoi).
     * Sinon 422 {@code boat-deposit-photo-required}.
     */
    private void assertDepositPhoto(BidEntity bid, UserEntity traveler, String photoKey) {
        boolean uploaded = photoKey != null && mediaUploads != null
                && mediaUploads.existsByObjectKeyAndOwnerIdAndBidIdAndPurposeAndSizeBytesGreaterThan(photoKey,
                        traveler.getId(), bid.getId(), com.yadony.api.common.media.MediaPurpose.TRACKING, 0L);
        if (!uploaded) {
            log.warn("Dépôt du colis {} refusé : photo {}", bid.getId(), photoKey == null ? "absente" : "non téléversée");
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "boat-deposit-photo-required", "problem.boat-deposit-photo-required");
        }
    }

    private String cleanGpsLabel(String label) {
        if (label == null || label.isBlank()) return null;
        String trimmed = label.trim();
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }

    private String resolvePhotoUrl(String photoKey) {
        if (photoKey == null || photoKey.startsWith("http")) return photoKey;
        return storageService.generatePresignedUrl(photoKey, Duration.ofHours(1));
    }

    public ConfirmCodeResponse getConfirmationCode(UUID bidId, String firebaseUid) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        if (!currentUser.getId().equals(bid.getSenderId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.seul-l-expediteur-peut-consulter-le-code-de");
        }

        return new ConfirmCodeResponse(
                bid.getConfirmationCode(),
                bid.getConfirmationCodeExpiry(),
                bid.isConfirmationCodePublicEnabled());
    }

    @Transactional
    public ConfirmCodeResponse setConfirmationCodePublicVisible(UUID bidId, String firebaseUid, boolean visible) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        if (!currentUser.getId().equals(bid.getSenderId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.seul-l-expediteur-peut-publier-le-code-de");
        }

        if (bid.getConfirmationCode() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-not-generated", "problem.code-not-generated.le-code-de-confirmation-n-est-pas-encore");
        }

        bid.setConfirmationCodePublicEnabled(visible);
        bidRepository.save(bid);

        auditService.log("TRACKING_CONFIRMATION_CODE", bidId,
                visible ? "CODE_PUBLIC_ENABLED" : "CODE_PUBLIC_DISABLED",
                currentUser.getId(), Map.of("bidId", bidId.toString()));

        return new ConfirmCodeResponse(
                bid.getConfirmationCode(),
                bid.getConfirmationCodeExpiry(),
                bid.isConfirmationCodePublicEnabled());
    }

    /**
     * Efface le code de retrait après trop d'essais faux, trace l'action et prévient
     * l'expéditeur, seul à pouvoir en générer un nouveau (FLUTTER-G1). Sans la
     * notification, le colis restait bloqué sans que personne ne sache quoi faire.
     */
    private void blockCodeAfterTooManyAttempts(BidEntity bid, UUID travelerId) {
        int attempts = bid.getConfirmationCodeAttempts();
        bid.setConfirmationCode(null);
        bid.setConfirmationCodeAttempts(0);
        bid.setConfirmationCodePublicEnabled(false);
        bidRepository.save(bid);
        auditService.log("TRACKING_CONFIRMATION_CODE", bid.getId(), "CODE_ATTEMPTS_EXCEEDED",
                travelerId, Map.of("bidId", bid.getId().toString(),
                        "attempts", String.valueOf(attempts)));
        eventPublisher.publishEvent(new ConfirmationCodeBlockedEvent(bid.getId(), bid.getSenderId()));
    }

    private static YadonyBusinessException tooManyAttempts() {
        // « code-blocked » et non « too-many-attempts » : ce dernier est partagé avec les
        // OTP, dont le texte app (« patientez quelques minutes ») ne s'applique pas ici —
        // attendre ne débloque rien, seul un nouveau code de l'expéditeur le fait.
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-blocked", "problem.code-blocked");
    }

    @Transactional
    public ConfirmCodeResponse refreshConfirmationCode(UUID bidId, String firebaseUid) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        UserEntity currentUser = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        if (!currentUser.getId().equals(bid.getSenderId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.seul-l-expediteur-peut-regenerer-le-code-de");
        }

        if (bid.getStatus() != BidStatus.ACCEPTED
                && bid.getStatus() != BidStatus.HANDED_OVER
                && bid.getStatus() != BidStatus.IN_TRANSIT
                && bid.getStatus() != BidStatus.ARRIVED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-accepted", "problem.bid-not-accepted.ce-colis-ne-peut-pas-recevoir-un-nouveau");
        }

        // Code absent ET colis pas encore remis : le DEPART n'a pas été scanné, il n'y a
        // rien à régénérer. Code absent sur un colis déjà remis : il a été effacé après
        // trois essais faux ou à l'expiration — c'est précisément le cas où l'expéditeur
        // doit pouvoir en obtenir un nouveau, sinon le colis n'est plus jamais confirmable
        // (un second scan DEPART est refusé, et processScan ne génère un code que depuis
        // ACCEPTED).
        if (bid.getConfirmationCode() == null && bid.getStatus() == BidStatus.ACCEPTED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-not-generated", "problem.code-not-generated.le-code-de-confirmation-n-est-pas-encore");
        }

        // Rate-limit : 5 régénérations maximum par fenêtre de 24h glissante
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime windowStart = bid.getConfirmationCodeRefreshWindowStart();
        if (windowStart != null && windowStart.isAfter(now.minusHours(24))) {
            if (bid.getConfirmationCodeRefreshCount() >= MAX_CODE_REFRESHES_PER_DAY) {
                throw YadonyBusinessException.localized(HttpStatus.TOO_MANY_REQUESTS, "too-many-refreshes", "problem.too-many-refreshes");
            }
            bid.setConfirmationCodeRefreshCount(bid.getConfirmationCodeRefreshCount() + 1);
        } else {
            bid.setConfirmationCodeRefreshCount(1);
            bid.setConfirmationCodeRefreshWindowStart(now);
        }

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        String newCode = com.yadony.api.matching.PickupCodes.newCode();
        LocalDateTime newExpiry = com.yadony.api.matching.ArrivalRules.renewedPickupCodeExpiry(announcement, tripDelayRepository);
        bid.setConfirmationCode(newCode);
        bid.setConfirmationCodeAttempts(0);
        bid.setConfirmationCodeExpiry(newExpiry);
        bid.setConfirmationCodePublicEnabled(false);
        bidRepository.save(bid);

        auditService.log("TRACKING_CONFIRMATION_CODE", bidId, "CODE_REFRESHED",
                currentUser.getId(), Map.of("bidId", bidId.toString()));

        return new ConfirmCodeResponse(newCode, newExpiry, bid.isConfirmationCodePublicEnabled());
    }

    // Un refus (code expiré, faux, trop d'essais) enregistre le compteur d'essais ou efface
    // le code avant de lever l'erreur : sans noRollbackFor, ces écritures étaient annulées
    // avec la transaction, la limite de trois essais ne s'appliquait jamais et un code
    // expiré n'était jamais effacé (FLUTTER-BA).
    @Transactional(noRollbackFor = YadonyBusinessException.class)
    public TrackingEventResponse confirmDelivery(UUID bidId, ConfirmDeliveryRequest request,
                                                 String firebaseUid) {
        // Verrou du colis : la livraison et une annulation (expéditeur, voyageur, admin) se
        // sérialisent ; le perdant relit le nouveau statut et refuse. Jamais COMPLETED et remboursé,
        // ni CANCELLED et versé.
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.transaction-introuvable"));

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        UserEntity traveler = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found", "problem.user-not-found"));

        TrackingActorPolicy.ScanActor actor = assertCanScan(announcement, traveler, TrackingSide.ARRIVAL,
                "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-confirmer");

        if (bid.getStatus() != BidStatus.ACCEPTED
                && bid.getStatus() != BidStatus.HANDED_OVER
                && bid.getStatus() != BidStatus.IN_TRANSIT
                && bid.getStatus() != BidStatus.ARRIVED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-accepted", "problem.bid-not-accepted.ce-colis-ne-peut-pas-etre-confirme-dans");
        }

        // Avant toute lecture du code : un essai avant le départ ne consomme aucune
        // des trois tentatives et ne révèle pas si le code est juste.
        assertTripDeparted(bid, announcement, traveler);

        if (bid.getConfirmationCode() == null) {
            // Colis déjà remis sans code : il a été bloqué (trop d'essais) ou a expiré.
            // Renvoyer le voyageur vers le scan DEPART, déjà fait, le laissait sans issue
            // (FLUTTER-G1) : seul l'expéditeur peut en générer un nouveau.
            if (bid.getStatus() != BidStatus.ACCEPTED) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-blocked", "problem.code-blocked.aucun-code-de-retrait-valide-demandez-a-l");
            }
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-not-generated", "problem.code-not-generated.le-code-de-confirmation-n-est-pas-encore2");
        }

        if (bid.getConfirmationCodeExpiry() != null
                && LocalDateTime.now(ZoneOffset.UTC).isAfter(bid.getConfirmationCodeExpiry())) {
            bid.setConfirmationCode(null);
            bid.setConfirmationCodeExpiry(null);
            bid.setConfirmationCodeAttempts(0);
            bid.setConfirmationCodePublicEnabled(false);
            bidRepository.save(bid);
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-expired", "problem.code-expired.le-code-de-confirmation-a-expire-demandez-a");
        }

        // Ligne héritée : compteur déjà au maximum avec un code encore présent (avant
        // FLUTTER-G1, le code n'était effacé qu'au quatrième essai).
        if (bid.getConfirmationCodeAttempts() >= MAX_CODE_ATTEMPTS) {
            blockCodeAfterTooManyAttempts(bid, traveler.getId());
            throw tooManyAttempts();
        }

        if (!bid.getConfirmationCode().equals(request.confirmationCode())) {
            bid.setConfirmationCodeAttempts(bid.getConfirmationCodeAttempts() + 1);
            int remaining = MAX_CODE_ATTEMPTS - bid.getConfirmationCodeAttempts();
            if (remaining <= 0) {
                // Le troisième essai faux bloque le code tout de suite : l'expéditeur voit
                // aussitôt « Générer un nouveau code » au lieu d'un code mort.
                blockCodeAfterTooManyAttempts(bid, traveler.getId());
                throw tooManyAttempts();
            }
            bidRepository.save(bid);
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-incorrect", "problem.code-incorrect.code-incorrect-tentative-s-restante-s", String.valueOf(remaining));
        }

        // Validée avant de consommer le code : une clé rejetée ne doit pas
        // laisser le colis COMPLETED sans sa photo de preuve.
        String photoKey = validatedPhotoKey(bid, request.photoUrl());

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
        event.setPhotoUrl(photoKey);
        event.setScanMethod(request.scanMethod());
        // Lieu de l'arrivée, comme pour les autres étapes (FLUTTER-2A).
        event.setGpsLat(request.gpsLat());
        event.setGpsLon(request.gpsLon());
        event.setGpsLabel(cleanGpsLabel(request.gpsLabel()));
        event.setActorId(actor.actorId());
        event.setStoreId(actor.storeIdOrNull());
        trackingEventRepository.save(event);

        eventPublisher.publishEvent(new DeliveryConfirmedEvent(bid.getId(), bid.getSenderId(), announcement.getTravelerId()));

        auditService.log("TRACKING_DELIVERY_CONFIRMED", event.getId(), "DELIVERY_CONFIRMED",
                traveler.getId(), Map.of("bidId", bid.getId().toString()));
        auditDelegatedScan(announcement, actor, bid, TrackingEventType.ARRIVEE);

        return toEventResponse(event, null, stepContext(announcement));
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
    private void assertTripDeparted(BidEntity bid, AnnouncementEntity announcement, UserEntity traveler) {
        if (com.yadony.api.matching.DepartureRules.hasDeparted(announcement, Instant.now())) {
            return;
        }
        // Mode recette (FLUTTER-FA, staging seulement) : un voyageur testeur valide la
        // livraison sans attendre le départ, pour dérouler la chaîne complète dans la journée.
        if (recetteMode.appliesTo(traveler)) {
            log.warn("Mode recette : livraison acceptée avant le départ du trajet, bidId={}", bid.getId());
            recetteMode.recordBypass(com.yadony.api.common.RecetteMode.ACTION_DELIVERY_BEFORE_DEPARTURE,
                    bid.getId(), traveler.getId(), Map.of(
                            "bidId", bid.getId().toString(),
                            "announcementId", announcement.getId().toString(),
                            "bidStatus", bid.getStatus().name()));
            return;
        }
        log.warn("Livraison refusée avant le départ du trajet : bidId={}", bid.getId());
        auditService.log("TRACKING_EVENT", bid.getId(), "DELIVERY_REFUSED_TRIP_NOT_DEPARTED",
                traveler.getId(), Map.of(
                        "bidId", bid.getId().toString(),
                        "bidStatus", bid.getStatus().name()));
        throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, TRIP_NOT_DEPARTED,
                "problem.trip-not-departed.resolved", messagesResolver.forRequest().get("problem.trip-not-departed"));
    }

    /**
     * À la remise du colis (DEPART), le voyageur prouve qu'il tient le bon colis : il scanne le QR
     * de l'expéditeur OU saisit le numéro de suivi, que seul l'expéditeur possède. Les étapes
     * suivantes ne le demandent plus. Un numéro envoyé est toujours vérifié. Absent, il n'est exigé
     * que si {@code yadony.tracking.require-number-on-depart} est vrai, et seulement hors scan QR :
     * les apps déjà installées ne l'envoient pas (FLUTTER-BC).
     */
    private void assertTrackingNumberOnDepart(BidEntity bid, String provided, ScanMethod scanMethod) {
        if (provided == null || provided.isBlank()) {
            if (requireNumberOnDepart && scanMethod != ScanMethod.QR) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "tracking-number-required", "problem.tracking-number-required");
            }
            return;
        }
        String expected = bid.getTrackingNumber();
        if (expected == null || !expected.equalsIgnoreCase(provided.trim())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "tracking-number-mismatch", "problem.tracking-number-mismatch");
        }
    }

    private LocalDateTime computeCodeExpiry(AnnouncementEntity announcement) {
        return com.yadony.api.matching.ArrivalRules.pickupCodeExpiry(announcement);
    }

    private String generateQrBase64(String content) {
        try {
            QRCodeWriter writer = new QRCodeWriter();
            Map<EncodeHintType, Object> hints = Map.of(
                    EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M,
                    EncodeHintType.MARGIN, 2,
                    EncodeHintType.CHARACTER_SET, "UTF-8"
            );
            BitMatrix matrix = writer.encode(content, BarcodeFormat.QR_CODE, 400, 400, hints);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MatrixToImageWriter.writeToStream(matrix, "PNG", out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            throw YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "qr-generation-error", "problem.qr-generation-error");
        }
    }
}
