package com.yadony.api.notifications;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.events.UserSuspendedEvent;
import com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent;
import com.yadony.api.cancellation.events.BidLostRematchPreparedEvent;
import com.yadony.api.cancellation.events.DeliveryNoShowReportedEvent;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.cancellation.events.TripRescheduleDecidedEvent;
import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.RescheduleDecision;
import com.yadony.api.cancellation.events.ParcelReturnedEvent;
import com.yadony.api.cancellation.events.ParcelReturnToSenderRequestedEvent;
import com.yadony.api.cancellation.events.ReturnDeadlineExpiredEvent;
import com.yadony.api.cancellation.events.ReturnDeadlineWarningEvent;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.kyc.events.UserKycVerifiedEvent;
import com.yadony.api.kyc.events.UserKycActionRequiredEvent;
import com.yadony.api.kyc.events.UserKycRevokedEvent;
import com.yadony.api.matching.events.AnnouncementInProgressEvent;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.matching.events.BidCreatedEvent;
import com.yadony.api.matching.events.CashBidCreatedEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.HandoverAlertEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.matching.events.TripDelayedEvent;
import com.yadony.api.matching.events.TripRescheduledEvent;
import com.yadony.api.ratings.events.RatingRequestsCreatedEvent;
import com.yadony.api.tracking.TripPromptDueEvent;
import com.yadony.api.messaging.SystemMessages;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import com.yadony.api.payments.events.MobileMoneyDepositFailedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentExpiredEvent;
import com.yadony.api.payments.events.PaymentReleasedEvent;
import com.yadony.api.tracking.events.ConfirmationCodeBlockedEvent;
import com.yadony.api.tracking.events.ConfirmationCodeRequestedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Central notification orchestrator. All business services must go through this class.
 * Never call FcmService or SmsService directly from outside this package.
 *
 * Critical events (PAYMENT_RELEASED, DELIVERY_CONFIRMED, DISPUTE_OPENED) are marked
 * is_critical=true so SmsFallbackScheduler sends an SMS if no ACK arrives within 60s.
 */
@Service
public class NotificationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);

    private final FcmService fcmService;
    private final SmsService smsService;
    private final UserRepository userRepository;
    private final NotificationService notificationService;
    private final BlockVisibility blockVisibility;
    private final MessagesResolver messagesResolver;
    private final NotificationEmailService notificationEmails;
    /** {@code null} dans les tests qui n'exercent pas les litiges. */
    private final OpenDisputeLookup openDisputes;

    /** Sans e-mails : tests qui n'exercent que le push et le feed. */
    public NotificationDispatcher(FcmService fcmService, SmsService smsService,
                                  UserRepository userRepository,
                                  NotificationService notificationService,
                                  BlockVisibility blockVisibility,
                                  MessagesResolver messagesResolver) {
        this(fcmService, smsService, userRepository, notificationService, blockVisibility,
                messagesResolver, null);
    }

    /** Sans lecture des litiges ouverts : chaque litige prévient les parties. */
    public NotificationDispatcher(FcmService fcmService, SmsService smsService,
                                  UserRepository userRepository,
                                  NotificationService notificationService,
                                  BlockVisibility blockVisibility,
                                  MessagesResolver messagesResolver,
                                  NotificationEmailService notificationEmails) {
        this(fcmService, smsService, userRepository, notificationService, blockVisibility,
                messagesResolver, notificationEmails, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public NotificationDispatcher(FcmService fcmService, SmsService smsService,
                                  UserRepository userRepository,
                                  NotificationService notificationService,
                                  BlockVisibility blockVisibility,
                                  MessagesResolver messagesResolver,
                                  NotificationEmailService notificationEmails,
                                  OpenDisputeLookup openDisputes) {
        this.notificationEmails = notificationEmails;
        this.openDisputes = openDisputes;
        this.fcmService = fcmService;
        this.smsService = smsService;
        this.userRepository = userRepository;
        this.notificationService = notificationService;
        this.blockVisibility = blockVisibility;
        this.messagesResolver = messagesResolver;
    }

    /**
     * Langue du destinataire d'une notification. Toujours {@link MessagesResolver#forUser},
     * jamais {@code forRequest()} : l'émetteur d'un événement n'a souvent aucun rapport
     * avec la requête HTTP courante (tâche planifiée, écouteur asynchrone), et même
     * lorsqu'une requête existe, c'est celle de l'ACTEUR, pas celle du destinataire.
     */
    public Messages messagesFor(UUID userId) {
        return messagesResolver.forUser(userId);
    }

    // ── Public API ───────────────────────────────────────────────────────────

    public void notifyUser(UUID userId, String title, String body, Map<String, String> data) {
        notifyUser(userId, title, body, data, true);
    }

    public void notifyUser(UUID userId, String title, String body, Map<String, String> data, boolean push) {
        String type = data.getOrDefault("type", "");
        var saved = notificationService.persist(userId, type, title, body, data, false);
        // Étape 5 du plan bruit : un reçu, une décision ou un récapitulatif part aussi par
        // e-mail ; une alerte ou un conseil part par e-mail à la place du push quand c'est possible.
        boolean pushReplaced = push && notificationEmails != null
                && notificationEmails.replacesPush(userId, type, data);
        sendEmail(userId, type, title, body, data);
        if (push && !pushReplaced) {
            Map<String, String> dataWithId = withNotificationId(data, saved.getId());
            fcmService.sendToUser(userId, title, body, dataWithId);
        }
    }

    /**
     * Comme {@link #notifyUser}, mais l'e-mail porte un corps distinct, plus long ({@code emailBody}), que ni le push ni
     * la boîte de l'app ne montrent : pour une information qui ne doit jamais s'afficher sur un écran verrouillé
     * (récapitulatif fiscal DAC7, ses montants).
     */
    public void notifyUserWithEmailDetail(UUID userId, String title, String body, String emailBody,
                                          Map<String, String> data) {
        String type = data.getOrDefault("type", "");
        var saved = notificationService.persist(userId, type, title, body, data, false);
        sendEmail(userId, type, title, emailBody, data);
        fcmService.sendToUser(userId, title, body, withNotificationId(data, saved.getId()));
    }

    private void sendEmail(UUID userId, String type, String title, String body, Map<String, String> data) {
        if (notificationEmails == null) {
            return;
        }
        try {
            notificationEmails.send(userId, type, title, body, data);
        } catch (RuntimeException e) {
            log.warn("E-mail de la notification {} non programmé : {}", type, e.getClass().getSimpleName());
        }
    }

    /**
     * Notification déclenchée par un autre utilisateur : rien n'est envoyé si l'émetteur
     * est masqué pour le destinataire (blocage sans transaction en cours).
     *
     * <p>Voie distincte de {@link #notifyUser} à dessein : la voie générique sert aussi aux
     * notifications système, sans émetteur, qu'un filtre silencieux glissé dans son corps
     * aurait rendues dépendantes d'une relation qui n'existe pas. Ici l'appelant déclare
     * l'émetteur, donc la question a un sens.
     *
     * <p>Ne jamais l'utiliser pour ce qui touche à une transaction en cours (paiement,
     * remise, arrivée, litige) : {@link BlockVisibility#isHidden} les laisserait passer de
     * toute façon, mais ces notifications ne doivent dépendre d'aucune règle de blocage.
     *
     * @return vrai si la notification a été émise, faux si elle a été supprimée
     */
    public boolean notifyUnlessBlocked(UUID recipientId, UUID actorId, String title, String body,
                                       Map<String, String> data) {
        return notifyUnlessBlocked(recipientId, actorId, title, body, data, true);
    }

    /** Variante de {@link #notifyUnlessBlocked} qui contrôle l'envoi du push. */
    public boolean notifyUnlessBlocked(UUID recipientId, UUID actorId, String title, String body,
                                       Map<String, String> data, boolean push) {
        if (blockVisibility.isHidden(recipientId, actorId)) {
            log.debug("Notification supprimée : émetteur {} masqué pour {}", actorId, recipientId);
            return false;
        }
        notifyUser(recipientId, title, body, data, push);
        return true;
    }

    // Critical: persisted with is_critical=true → SmsFallbackScheduler sends SMS if no ACK in 60s
    private void notifyCritical(UUID userId, String title, String body, Map<String, String> data) {
        var saved = notificationService.persist(userId, data.getOrDefault("type", ""), title, body, data, true);
        sendEmail(userId, data.getOrDefault("type", ""), title, body, data);
        Map<String, String> dataWithId = withNotificationId(data, saved.getId());
        fcmService.sendToUser(userId, title, body, dataWithId);
    }

    private static Map<String, String> withNotificationId(Map<String, String> original, UUID id) {
        var copy = new HashMap<>(original);
        copy.put("notificationId", id.toString());
        return copy;
    }

    public void notifyBySms(String phoneNumber, String message) {
        smsService.send(phoneNumber, message);
    }

    // ── Story 8.2 — Event listeners ──────────────────────────────────────────

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onBidCreated(BidCreatedEvent event) {
        if (event.isNegotiated()) {
            // Prix convenu dans le fil du trajet : le voyageur n'a pas de nouvelle demande à découvrir, il reçoit
            // « Transport payé » (BidNegotiationPaymentNotificationListener), qui ouvre le fil. Une seule push.
            return;
        }
        notifyNewBid(event.getBidId(), event.getAnnouncementId(), event.getTravelerId(),
                event.getSenderId(), event.getSenderFirstName(), event.getWeightKg(),
                event.getCorridor());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onCashBidCreated(CashBidCreatedEvent event) {
        if (event.negotiated()) {
            notifyNegotiatedCommissionDue(event);
            return;
        }
        notifyNewBid(event.bidId(), event.announcementId(), event.travelerId(),
                event.senderId(), event.senderFirstName(), event.weightKg(), event.corridor());
    }

    /** Type de la notification « prix accepté, réglez la commission » (FLUTTER-H7). */
    static final String BID_NEGOTIATION_COMMISSION_DUE = "BID_NEGOTIATION_COMMISSION_DUE";

    /**
     * Accord en espèces conclu dans le fil d'un trajet : le voyageur n'a pas de demande à
     * étudier, il doit régler la commission. Le lien ouvre le
     * fil ({@code bids/{id}/negotiation}), où se trouve le bouton de règlement. Même règle de
     * blocage que la demande : l'accord vient de l'expéditeur autant que du voyageur.
     */
    private void notifyNegotiatedCommissionDue(CashBidCreatedEvent event) {
        var text = NotificationTexts.bidNegotiationCommissionDue(
                messagesFor(event.travelerId()), event.senderFirstName());
        notifyUnlessBlocked(event.travelerId(), event.senderId(), text.title(), text.body(),
                Map.of("type", BID_NEGOTIATION_COMMISSION_DUE,
                       "bidId", event.bidId().toString(),
                       "announcementId", event.announcementId().toString()));
    }

    private void notifyNewBid(UUID bidId, UUID announcementId, UUID travelerId, UUID senderId,
                              String senderFirstName, BigDecimal weightKg, String corridor) {
        var text = NotificationTexts.newBid(messagesFor(travelerId), senderFirstName, weightKg, corridor);
        // Une nouvelle demande est déclenchée par l'expéditeur : rien ne part si le
        // voyageur et lui sont masqués l'un pour l'autre.
        notifyUnlessBlocked(travelerId, senderId, text.title(), text.body(),
                Map.of("type", "BID_CREATED",
                       "bidId", bidId.toString(),
                       "announcementId", announcementId.toString()));
    }

    public void onHandoverAlert(HandoverAlertEvent event) {
        var text = NotificationTexts.handoverReminder(messagesFor(event.senderId()), event.handoverLocation());
        notifyCritical(event.senderId(), text.title(), text.body(),
                Map.of("type", "HANDOVER_REMINDER_H2",
                       "bidId", event.bidId().toString()));
    }

    /**
     * Code de retrait bloqué après trop d'essais faux du voyageur (FLUTTER-G1) : seul
     * l'expéditeur peut en générer un nouveau, depuis le détail du colis (bids/{id}).
     * Après commit : la transaction de confirmDelivery se termine par une erreur métier
     * sans rollback, l'effacement du code est donc bien en base quand l'app rouvre le colis.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onConfirmationCodeBlocked(ConfirmationCodeBlockedEvent event) {
        var text = NotificationTexts.confirmationCodeBlocked(messagesFor(event.senderId()));
        notifyUser(event.senderId(), text.title(), text.body(),
                Map.of("type", "CONFIRMATION_CODE_BLOCKED", "bidId", event.bidId().toString()));
    }

    /**
     * Le voyageur demande un nouveau code de retrait (FLUTTER-G2) : le code a été bloqué
     * ou a expiré. Le lien {@code bids/{id}?action=new-code} ouvre directement la
     * régénération ({@code POST /tracking/{bidId}/refresh-code}) ; une app antérieure qui
     * ignore la query ouvre le colis, où le bloc « Générer un nouveau code » est affiché.
     * Même préférence que le code bloqué (activité colis) : la notification reste dans
     * le fil même si le push est coupé.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onConfirmationCodeRequested(ConfirmationCodeRequestedEvent event) {
        var text = NotificationTexts.confirmationCodeRequested(messagesFor(event.senderId()));
        notifyUser(event.senderId(), text.title(), text.body(),
                Map.of("type", "CONFIRMATION_CODE_REQUESTED", "bidId", event.bidId().toString()));
    }

    // fallbackExecution : le webhook Didit publie l'événement hors transaction (FLUTTER-RC).
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Async
    public void onUserKycVerified(UserKycVerifiedEvent event) {
        var text = NotificationTexts.kycVerified(messagesFor(event.getUserId()));
        notifyUser(event.getUserId(), text.title(), text.body(), Map.of("type", "KYC_VERIFIED"));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onUserKycActionRequired(UserKycActionRequiredEvent event) {
        var text = NotificationTexts.kycActionRequired(messagesFor(event.userId()));
        notifyUser(event.userId(), text.title(), text.body(), Map.of("type", "KYC_ACTION_REQUIRED"));
    }

    /**
     * Verification retiree par un administrateur. Meme type de donnees que le refus
     * ({@code KYC_ACTION_REQUIRED}) : l'application ouvre deja l'ecran KYC sur ce type, ou le
     * libelle du code de refus est affiche. Le motif interne de l'admin n'est jamais transmis.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onUserKycRevoked(UserKycRevokedEvent event) {
        var text = NotificationTexts.kycRevoked(messagesFor(event.userId()));
        notifyUser(event.userId(), text.title(), text.body(), Map.of("type", "KYC_ACTION_REQUIRED"));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onParcelReturned(ParcelReturnedEvent event) {
        Map<String, String> data = Map.of(
                "type", "PARCEL_RETURNED", "bidId", event.bidId().toString());
        var forSender = NotificationTexts.parcelReturnedForSender(messagesFor(event.senderId()));
        var forTraveler = NotificationTexts.parcelReturnedForTraveler(messagesFor(event.travelerId()));
        notifyUser(event.senderId(), forSender.title(), forSender.body(), data);
        notifyUser(event.travelerId(), forTraveler.title(), forTraveler.body(), data);
    }

    /**
     * L'expéditeur a annulé un colis déjà remis : le voyageur doit le lui rendre avant le
     * délai, contre le code de retour (PR #447). Vers le colis, préférence « activité colis ».
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onParcelReturnToSenderRequested(ParcelReturnToSenderRequestedEvent event) {
        if (event.travelerId() == null) return;
        var text = NotificationTexts.parcelReturnToSender(messagesFor(event.travelerId()), event.returnDeadline());
        notifyUser(event.travelerId(), text.title(), text.body(),
                Map.of("type", "PARCEL_RETURN_TO_SENDER", "bidId", event.bidId().toString()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onReturnDeadlineWarning(ReturnDeadlineWarningEvent event) {
        Map<String, String> data = Map.of(
                "type", "RETURN_DEADLINE_WARNING", "bidId", event.bidId().toString());
        var forSender = NotificationTexts.returnDeadlineWarningForSender(messagesFor(event.senderId()));
        var forTraveler = NotificationTexts.returnDeadlineWarningForTraveler(messagesFor(event.travelerId()));
        notifyUser(event.senderId(), forSender.title(), forSender.body(), data);
        notifyUser(event.travelerId(), forTraveler.title(), forTraveler.body(), data);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onReturnDeadlineExpired(ReturnDeadlineExpiredEvent event) {
        Map<String, String> data = Map.of(
                "type", "RETURN_DEADLINE_EXPIRED", "bidId", event.bidId().toString());
        if (event.senderId() != null) {
            var text = NotificationTexts.returnDeadlineExpired(messagesFor(event.senderId()));
            notifyUser(event.senderId(), text.title(), text.body(), data);
        }
        if (event.travelerId() != null) {
            var text = NotificationTexts.returnDeadlineExpired(messagesFor(event.travelerId()));
            notifyUser(event.travelerId(), text.title(), text.body(), data);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onBidAccepted(BidAcceptedEvent event) {
        if (event.isMobileMoney()) {
            // Le paiement suit dans l'application : ce push remplace « Demande acceptée ! »
            // et ouvre l'écran d'attente. Persisté ET poussé. Aucun délai annoncé : le
            // paiement n'a pas d'échéance.
            var pay = NotificationTexts.mobileMoneyPaymentPending(messagesFor(event.getSenderId()));
            notifyUser(event.getSenderId(), pay.title(), pay.body(),
                    bidData("MM_PAYMENT_PENDING", event.getBidId(), event.isShopping()));
            return;
        }
        // publicDisplayName : source unique du nom d'affichage ; le catalogue le réduit
        // ensuite à « Prénom I. » pour tenir dans le corps, et reste générique sans nom.
        String name = userRepository.findById(event.getTravelerId())
                .map(com.yadony.api.auth.UserEntity::publicDisplayName)
                .orElse(null);
        var text = NotificationTexts.bidAccepted(messagesFor(event.getSenderId()), name);
        notifyUnlessBlocked(event.getSenderId(), event.getTravelerId(), text.title(), text.body(),
                bidData("BID_ACCEPTED", event.getBidId(), event.isShopping()), true);
    }

    /**
     * Données d'une notification qui ouvre un colis. Achat en ligne : {@code parcelKind=SHOPPING}, l'app ouvre alors la
     * demande du client (transport à payer) ou l'adresse du voyageur (transport réglé) au lieu de la fiche.
     */
    private static Map<String, String> bidData(String type, UUID bidId, boolean shopping) {
        return shopping
                ? Map.of("type", type, "bidId", bidId.toString(), "parcelKind", "SHOPPING")
                : Map.of("type", type, "bidId", bidId.toString());
    }

    // ── MobileMoneyPaymentConfirmedEvent / MobileMoneyDepositFailedEvent ─────────────────────

    /**
     * Deposit COMPLETED : expéditeur et voyageur reçoivent chacun une simple confirmation.
     *
     * <p>La notification voyageur est {@code notifyUser}, PAS
     * {@code notifyCritical}. {@code MOBILE_MONEY_PAYMENT_CONFIRMED} n'est pas dans
     * {@link NotificationTypes#CRITICAL} : {@code notifyCritical} persisterait quand même
     * {@code is_critical=true} (il ne consulte jamais cette liste avant d'écrire), mais
     * {@code FcmService} recalcule lui la criticité DEPUIS cette même liste pour décider
     * {@code content-available} — ne l'y trouvant pas, iOS ne réveillerait jamais
     * l'application, l'ACK ne partirait jamais, et {@code SmsFallbackScheduler} (qui, lui,
     * ne sélectionne QUE sur la colonne persistée {@code is_critical}, jamais sur le type)
     * enverrait un SMS 60 s plus tard À CHAQUE paiement confirmé. Le voyageur n'a rien
     * d'urgent à faire dans la minute qui suit cette confirmation — l'urgence de la remise
     * est déjà portée par {@code HANDOVER_REMINDER_H2}, qui reste critique.
     *
     * <p>Le type émis est {@code MOBILE_MONEY_PAYMENT_CONFIRMED},
     * pas un type inventé — déjà enregistré dans {@link NotificationCategory} (PAIEMENTS),
     * {@link NotificationDeeplink} (ouvre le bid) et {@code NotificationPrefsService}
     * (suit {@code pushActivityBids}), et déjà backfillé par la migration V238.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onMobileMoneyPaymentConfirmed(MobileMoneyPaymentConfirmedEvent event) {
        Map<String, String> data = Map.of("type", "MOBILE_MONEY_PAYMENT_CONFIRMED", "bidId", event.bidId().toString());
        var forSender = NotificationTexts.mobileMoneyPaymentConfirmed(messagesFor(event.senderId()));
        var forTraveler = NotificationTexts.mobileMoneyPaymentReceived(messagesFor(event.travelerId()));
        // Le client d'un achat en ligne reçoit l'adresse du voyageur ; le voyageur, lui, ouvre la fiche du colis.
        notifyUser(event.senderId(), forSender.title(), forSender.body(),
                bidData("MOBILE_MONEY_PAYMENT_CONFIRMED", event.bidId(), event.shopping()));
        notifyUser(event.travelerId(), forTraveler.title(), forTraveler.body(), data);
    }

    /**
     * Deposit FAILED : seul l'expéditeur est notifié, c'est lui qui peut relancer un
     * paiement. Type dédié {@code MOBILE_MONEY_PAYMENT_FAILED}, enregistré dans les trois
     * catalogues (aucune ligne de migration nécessaire — un type qui n'a jamais été émis n'a
     * aucune ligne historique à corriger).
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onMobileMoneyDepositFailed(MobileMoneyDepositFailedEvent event) {
        var text = NotificationTexts.mobileMoneyPaymentFailed(messagesFor(event.senderId()));
        notifyUser(event.senderId(), text.title(), text.body(),
                Map.of("type", "MOBILE_MONEY_PAYMENT_FAILED", "bidId", event.bidId().toString()));
    }

    /**
     * Deadline de paiement dépassée : expéditeur et voyageur reçoivent chacun une
     * notification. {@code notifyUser}, jamais {@code notifyCritical} : {@code MM_PAYMENT_EXPIRED}
     * n'est pas dans {@link NotificationTypes#CRITICAL} (même motif que
     * {@code onMobileMoneyPaymentConfirmed}) — un SMS de repli 60 s après CHAQUE
     * expiration serait un défaut, pas une amélioration. Type enregistré dans les trois
     * catalogues ({@link NotificationCategory}, {@link NotificationDeeplink},
     * {@code NotificationPrefsService}) et leurs trois tests d'énumération manuelle.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onMobileMoneyPaymentExpired(MobileMoneyPaymentExpiredEvent event) {
        Map<String, String> data = Map.of("type", "MM_PAYMENT_EXPIRED", "bidId", event.bidId().toString());
        var forSender = NotificationTexts.mobileMoneyPaymentExpired(messagesFor(event.senderId()));
        notifyUser(event.senderId(), forSender.title(), forSender.body(), data);
        if (event.travelerId() != null) {
            var forTraveler = NotificationTexts.mobileMoneyPaymentExpiredForTraveler(messagesFor(event.travelerId()));
            notifyUser(event.travelerId(), forTraveler.title(), forTraveler.body(), data);
        }
    }

    /**
     * L'expéditeur a annulé sa demande avant de payer : le voyageur est prévenu s'il la
     * connaissait (acceptée en mobile money, ou prix négocié). Notification persistée (in-app)
     * et poussée ; pas critique, donc pas de SMS de repli.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onBidCancelledBeforePayment(BidCancelledBeforePaymentEvent event) {
        if (!event.travelerAware() || event.travelerId() == null) {
            return;
        }
        var text = NotificationTexts.bidCancelledBeforePaymentForTraveler(
                messagesFor(event.travelerId()), event.releasedKg() != null);
        notifyUser(event.travelerId(), text.title(), text.body(),
                Map.of("type", "BID_CANCELLED_BEFORE_PAYMENT", "bidId", event.bidId().toString()));
    }

    @EventListener @Async
    public void onBidRejected(BidRejectedEvent event) {
        if (event.isRematchEligible()) return; // relayé par onBidLostRematchPrepared (X2/X3)
        // FLUTTER-HS : l'expéditeur qui annule lui-même sa demande recevait « Demande refusée
        // — Le voyageur a refusé votre demande ». Il est l'auteur de l'action : rien à lui
        // notifier. Seule la notification est filtrée ; l'événement reste publié pour le
        // remboursement, la restitution des kilos et les autres consommateurs.
        if (BidRejectedEvent.REASON_CANCELLED_BY_SENDER.equals(event.getReason())) return;
        // Annulation par l'administration : les deux parties sont prévenues par
        // onAdminBidCancelled, avec un libellé qui n'accuse pas le voyageur d'un refus.
        if (BidRejectedEvent.REASON_CANCELLED_BY_ADMIN.equals(event.getReason())) return;
        // Achat en ligne reporté trop longtemps, annulé par le système : l'expéditeur (remboursé) et le voyageur sont
        // prévenus par ShoppingStrayNotificationListener, avec un libellé qui n'accuse personne d'un refus.
        if (BidRejectedEvent.REASON_SHOPPING_DEFERRAL_EXPIRED.equals(event.getReason())) return;
        // Lot B (revue round 3) : le motif technique ANNOUNCEMENT_DELETED (posé par
        // AnnouncementService#removeByAdmin, rematchEligible=false car décision de
        // modération) n'est PAS un refus du voyageur — le libellé générique « Demande
        // refusée » accusait à tort un voyageur qui n'avait rien fait, et ne mentionnait
        // jamais que l'expéditeur allait être remboursé.
        if (BidEntity.REJECTION_ANNOUNCEMENT_DELETED.equals(event.getReason())) {
            var withdrawn = NotificationTexts.bidRejectedTripWithdrawn(messagesFor(event.getSenderId()));
            notifyUser(event.getSenderId(), withdrawn.title(), withdrawn.body(),
                    Map.of("type", "BID_REJECTED", "bidId", event.getBidId().toString()));
            return;
        }
        Messages messages = messagesFor(event.getSenderId());
        var withReason = NotificationTexts.bidRejectedWithReason(messages, event.getReason(), false);
        var rejected = withReason != null ? withReason : NotificationTexts.bidRejected(messages);
        notifyUser(event.getSenderId(), rejected.title(), rejected.body(),
                Map.of("type", "BID_REJECTED", "bidId", event.getBidId().toString()));
    }

    /**
     * Colis annulé par l'administration : l'expéditeur (remboursé si un paiement était engagé)
     * et le voyageur sont prévenus, chacun dans sa langue. Le motif interne de l'admin n'est
     * jamais transmis.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onAdminBidCancelled(com.yadony.api.cancellation.events.AdminBidCancelledEvent event) {
        Map<String, String> data = Map.of("type", "BID_CANCELLED_BY_ADMIN", "bidId", event.bidId().toString());
        if (event.senderId() != null) {
            var forSender = NotificationTexts.bidCancelledByAdminForSender(
                    messagesFor(event.senderId()), event.refundRequested());
            notifyUser(event.senderId(), forSender.title(), forSender.body(), data);
        }
        if (event.travelerId() != null) {
            var forTraveler = NotificationTexts.bidCancelledByAdminForTraveler(
                    messagesFor(event.travelerId()), event.parcelWithTraveler());
            notifyUser(event.travelerId(), forTraveler.title(), forTraveler.body(), data);
        }
    }

    // Notification unique (BID_REJECTED conservé) pour un bid perdu par annulation/refus voyageur,
    // avec deep link rematch si des suggestions existent. Même pattern AFTER_COMMIT + @Async que
    // onTripCancelled : le deep link cancellationId ne doit jamais partir avant que
    // BidLostRematchListener (cancellation/) ait commité la CancellationEntity + les suggestions.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onBidLostRematchPrepared(BidLostRematchPreparedEvent event) {
        // Lot B (revue round 3) : au sein des motifs « initiés par le voyageur »
        // (cancelledByTraveler=true), une suppression de trajet (deleteAnnouncement) n'est
        // pas une annulation de transport — libellé dédié plutôt que le texte générique.
        NotificationTexts.BidLoss loss;
        if (BidEntity.REJECTION_ANNOUNCEMENT_DELETED.equals(event.reason())) {
            loss = NotificationTexts.BidLoss.TRIP_DELETED;
        } else if (event.cancelledByTraveler()) {
            loss = NotificationTexts.BidLoss.TRANSPORT_CANCELLED;
        } else {
            loss = NotificationTexts.BidLoss.REFUSED;
        }
        int n = event.suggestionCount();
        // Défense : count > 0 avec cancellationId null ne devrait pas arriver (contrat X2 garantit
        // cancellationId non-null dès que suggestionCount > 0), mais si ça survient on retombe
        // sur le corps "remboursement en cours" sans deep link plutôt que de risquer un NPE.
        Messages messages = messagesFor(event.senderId());
        if (n > 0 && event.cancellationId() != null) {
            // Avec des alternatives, le push garde le nombre de voyageurs proposés : le motif
            // du refus reste lisible sur le détail de la demande (72 caractères au plus).
            var text = NotificationTexts.bidLostWithRematch(messages, loss, n);
            notifyUser(event.senderId(), text.title(), text.body(),
                    Map.of("type", "BID_REJECTED",
                           "bidId", event.bidId().toString(),
                           "cancellationId", event.cancellationId().toString()));
        } else {
            var withReason = loss == NotificationTexts.BidLoss.REFUSED
                    ? NotificationTexts.bidRejectedWithReason(messages, event.reason(), true) : null;
            var text = withReason != null ? withReason : NotificationTexts.bidLostRefund(messages, loss);
            notifyUser(event.senderId(), text.title(), text.body(),
                    Map.of("type", "BID_REJECTED", "bidId", event.bidId().toString()));
        }
    }

    // Le deep link cancellationId ne doit pas partir avant le commit de cancelTrip
    // (rollback → push mensonger ; race → 404 sur GET /cancellations/{id}/rematch-suggestions).
    // Pattern reproduit de TripCancelledEventListener (payments) : AFTER_COMMIT + @Async, sans
    // @Transactional(REQUIRES_NEW) — ce listener ne fait que lire/notifier, pas de refund à isoler.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onTripCancelled(TripCancelledEvent event) {
        if (event.getAffectedSenderIds() == null) return;
        List<UUID> senderIds = event.getAffectedSenderIds();
        List<UUID> bidIds = event.getAffectedBidIds();
        // Retrait de l'expéditeur après un report : c'est lui qui a agi, le trajet n'est
        // pas annulé (le voyageur est prévenu par onTripRescheduleDecided ou
        // onParcelReturnToSenderRequested). Seul un colis déjà remis vaut à l'expéditeur
        // PARCEL_RETURN_REQUIRED : son code de retour est dans le suivi.
        if (CancellationReason.TRIP_RESCHEDULE_WITHDRAWN.name().equals(event.getReason())) {
            if (bidIds == null || bidIds.size() != senderIds.size()) return;
            for (int i = 0; i < senderIds.size(); i++) {
                if (event.getReturnRequiredBidIds().contains(bidIds.get(i))) {
                    notifyTripCancelledSender(event, senderIds.get(i), bidIds.get(i));
                }
            }
            return;
        }
        // Les deux listes sont alignées (un expéditeur par bid). Un émetteur qui ne les
        // alignerait pas retombe sur l'ancien envoi par expéditeur, sans colis cible.
        boolean aligned = bidIds != null && bidIds.size() == senderIds.size();
        for (int i = 0; i < senderIds.size(); i++) {
            notifyTripCancelledSender(event, senderIds.get(i), aligned ? bidIds.get(i) : null);
        }
    }

    /**
     * Une notification par colis annulé, toujours vers ce colis quand il est connu (FLUTTER-F7) :
     * sans {@code bidId}, le tap ouvrait l'historique des envois. Un colis déjà remis au
     * voyageur reçoit {@code PARCEL_RETURN_REQUIRED} : l'expéditeur doit le récupérer avec son
     * code de retour (FLUTTER-FK), le « trajet annulé » générique n'en disait rien.
     */
    private void notifyTripCancelledSender(TripCancelledEvent event, UUID senderId, UUID bidId) {
        Messages m = messagesFor(senderId);
        Map<String, String> data = new HashMap<>();
        if (bidId != null) data.put("bidId", bidId.toString());
        TripCancelledEvent.RematchBySenderInfo info = event.getRematchBySender().get(senderId);
        if (bidId != null && event.getReturnRequiredBidIds().contains(bidId)) {
            // Une seule notification : le retour du colis d'abord (le tap ouvre le colis et son
            // code de retour), puis les trajets qui permettront de le renvoyer, s'il y en a.
            data.put("type", "PARCEL_RETURN_REQUIRED");
            NotificationText text;
            if (info != null && info.suggestionCount() > 0 && info.cancellationId() != null) {
                text = NotificationTexts.parcelReturnRequiredWithRematch(m, info.suggestionCount());
                data.put("cancellationId", info.cancellationId().toString());
            } else {
                text = NotificationTexts.parcelReturnRequired(m);
            }
            notifyUser(senderId, text.title(), text.body(), Map.copyOf(data));
            return;
        }
        data.put("type", "TRIP_CANCELLED");
        NotificationText text;
        if (info == null) {
            text = NotificationTexts.tripCancelledRefund(m);
        } else if (info.suggestionCount() > 0) {
            text = NotificationTexts.tripCancelledWithRematch(m, info.suggestionCount());
            data.put("cancellationId", info.cancellationId().toString());
        } else {
            text = NotificationTexts.tripCancelledNoTraveler(m);
        }
        notifyUser(senderId, text.title(), text.body(), Map.copyOf(data));
    }

    /**
     * Report du trajet. Colis accepté ou remis : notification critique (SMS de repli sans
     * ACK), l'expéditeur doit choisir entre garder son colis et se retirer. Demande pas
     * encore acceptée : simple information.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onTripRescheduled(TripRescheduledEvent event) {
        for (TripRescheduledEvent.Target target : event.targets()) {
            Messages m = messagesFor(target.senderId());
            var text = NotificationTexts.tripRescheduled(m, event.newDepartureDate(),
                    target.decisionRequired());
            Map<String, String> data = Map.of("type", "TRIP_RESCHEDULED", "bidId", target.bidId().toString(),
                    "announcementId", event.announcementId().toString());
            if (target.decisionRequired()) {
                notifyCritical(target.senderId(), text.title(), text.body(), data);
            } else {
                notifyUser(target.senderId(), text.title(), text.body(), data);
            }
        }
    }

    /**
     * Retard annoncé par le voyageur : chaque expéditeur d'un colis en route reçoit la nouvelle fourchette
     * d'arrivée estimée, en push et par e-mail ({@link NotificationEmailPolicy}). Aucune décision à prendre :
     * pas de notification critique.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onTripDelayed(TripDelayedEvent event) {
        for (TripDelayedEvent.Target target : event.targets()) {
            var text = NotificationTexts.tripDelayed(messagesFor(target.senderId()),
                    event.arrivalDate(), event.arrivalDateMax());
            notifyUser(target.senderId(), text.title(), text.body(),
                    Map.of("type", "TRIP_DELAYED", "bidId", target.bidId().toString(),
                            "announcementId", event.announcementId().toString()));
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onTripRescheduleDecided(TripRescheduleDecidedEvent event) {
        if (event.travelerId() == null) return;
        boolean kept = event.decision() == RescheduleDecision.KEEP;
        // Colis déjà remis : PARCEL_RETURN_TO_SENDER prévient le voyageur (date et code de
        // retour), « colis retiré, il est remboursé » ferait doublon.
        if (!kept && event.parcelReturnRequired()) return;
        Messages m = messagesFor(event.travelerId());
        var text = kept ? NotificationTexts.tripRescheduleKept(m, event.senderFirstName()) : NotificationTexts.tripRescheduleWithdrawn(m);
        notifyUser(event.travelerId(), text.title(), text.body(),
                Map.of("type", kept ? "TRIP_RESCHEDULE_KEPT" : "TRIP_RESCHEDULE_WITHDRAWN",
                       "bidId", event.bidId().toString()));
    }

    @EventListener @Async
    public void onDeliveryNoShowReported(DeliveryNoShowReportedEvent event) {
        Map<String, String> data = Map.of("type", "DELIVERY_NOSHOW_REPORTED", "bidId", event.getBidId().toString());
        if (event.isReportedByTraveler()) {
            var text = NotificationTexts.deliveryNoShowForSender(messagesFor(event.getSenderId()));
            notifyUser(event.getSenderId(), text.title(), text.body(), data);
        } else {
            var text = NotificationTexts.deliveryNoShowForTraveler(messagesFor(event.getTravelerId()));
            notifyUser(event.getTravelerId(), text.title(), text.body(), data);
        }
    }

    /** FLUTTER-E2 : nouveau rendez-vous de livraison fixé par l'expéditeur pendant la garde. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onDeliveryRetryAppointmentSet(
            com.yadony.api.cancellation.events.DeliveryRetryAppointmentSetEvent event) {
        if (event.travelerId() == null) return;
        var text = NotificationTexts.deliveryRetryAppointmentForTraveler(messagesFor(event.travelerId()));
        notifyUser(event.travelerId(), text.title(), text.body(),
                Map.of("type", "DELIVERY_RETRY_APPOINTMENT", "bidId", event.bidId().toString()));
    }

    /**
     * FLUTTER-E2 : garde échue, colis « non réclamé » — les deux parties sont prévenues. Commande en ligne payée en
     * espèces à la livraison (marqueur de l'événement, posé par {@code UnclaimedParcelScheduler} d'après le colis) :
     * rien n'a été payé ni versé, textes dédiés.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onParcelUnclaimed(com.yadony.api.cancellation.events.ParcelUnclaimedEvent event) {
        Map<String, String> data = Map.of("type", "PARCEL_UNCLAIMED", "bidId", event.bidId().toString());
        boolean cashOnDelivery = event.cashOnDelivery();
        if (event.senderId() != null) {
            var text = NotificationTexts.parcelUnclaimedForSender(messagesFor(event.senderId()), cashOnDelivery);
            notifyUser(event.senderId(), text.title(), text.body(), data);
        }
        if (event.travelerId() != null) {
            var text = NotificationTexts.parcelUnclaimedForTraveler(messagesFor(event.travelerId()), cashOnDelivery);
            notifyUser(event.travelerId(), text.title(), text.body(), data);
        }
    }

    // Critical events — SMS fallback triggered by SmsFallbackScheduler after 60s without ACK

    @EventListener @Async
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        // Le prénom du voyageur tel que l'app l'affiche partout (publicDisplayName, réduit en « Prénom I. »),
        // jamais un numéro. Pas de ratingRequestId dans les données : la demande d'avis naît après commit,
        // en course avec ce push asynchrone ; le deeplink ne dépend que du bidId.
        String travelerName = userRepository.findById(event.getTravelerId())
                .map(com.yadony.api.auth.UserEntity::publicDisplayName)
                .orElse(null);
        var text = NotificationTexts.deliveryConfirmed(messagesFor(event.getSenderId()), travelerName);
        notifyCritical(event.getSenderId(), text.title(), text.body(),
                Map.of("type", "DELIVERY_CONFIRMED", "bidId", event.getBidId().toString()));
    }

    /**
     * Les demandes d'avis existent : le voyageur dont ce n'est pas le scan est invité à noter l'expéditeur.
     * Après commit, pour que l'app trouve la demande en ouvrant le push ; {@code fallbackExecution} pour un
     * événement publié hors transaction. Rien quand le voyageur a scanné lui-même : il sait déjà que le colis
     * est arrivé.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Async
    public void onRatingRequestsCreated(RatingRequestsCreatedEvent event) {
        if (event.confirmedByTraveler()) {
            return;
        }
        String senderName = userRepository.findById(event.senderId())
                .map(com.yadony.api.auth.UserEntity::publicDisplayName)
                .orElse(null);
        var text = NotificationTexts.ratingRequested(messagesFor(event.travelerId()), senderName);
        notifyUnlessBlocked(event.travelerId(), event.senderId(), text.title(), text.body(),
                Map.of("type", "RATING_REQUESTED", "bidId", event.bidId().toString()));
    }

    // Trajet arrivé à destination — notif expéditeur par colis (instructions de retrait)
    @EventListener @Async
    public void onTripArrived(TripArrivedEvent event) {
        for (TripArrivedEvent.BidTarget target : event.getTargets()) {
            // bidId par expéditeur : le push et la notification persistée ouvrent
            // le détail de SON colis, où vivent les instructions de retrait
            // (NotificationDeeplink → bids/{id}). Sans lui, l'app tombait sur
            // l'écran générique et le texte « les instructions sont dans le
            // suivi » ne menait nulle part.
            Map<String, String> data = Map.of("type", "TRIP_ARRIVED",
                    "announcementId", event.getAnnouncementId().toString(),
                    "bidId", target.bidId().toString());
            var text = NotificationTexts.tripArrived(messagesFor(target.senderId()),
                    target.recipientName(), target.recipientIsSender());
            notifyUser(target.senderId(), text.title(), text.body(), data);
        }
    }

    /**
     * Rail carte (constructeur 4-arg legacy, EUR/mobileMoney=false) : inchangé, même type
     * "PAYMENT_RELEASED", même {@code notifyCritical} (délai de virement J+1, suivi ACK / SMS
     * de repli historique).
     *
     * <p>Rail pawaPay : texte et devise locale dédiés
     * ({@link NotificationTexts#mobileMoneyPayoutSent}), mais {@code notifyUser} — JAMAIS
     * {@code notifyCritical}. Un versement mobile money n'est publié qu'à la confirmation
     * {@code COMPLETED} du payout ({@code MobileMoneyPayoutOutcomeListener}) : l'argent est
     * déjà arrivé, rien d'urgent ne reste à faire dans la minute qui suit — un SMS de repli
     * 60 s plus tard serait un défaut, pas une amélioration (même motif que
     * {@code onMobileMoneyPaymentConfirmed}). Type "PAYMENT_RELEASED" réutilisé
     * volontairement (déjà catalogué dans NotificationCategory/NotificationDeeplink) plutôt
     * qu'un type inventé : {@code notifyUser} persiste toujours {@code is_critical=false}
     * quel que soit le type, donc aucun risque de déclencher le repli SMS malgré ce type
     * présent dans {@link NotificationTypes#CRITICAL} pour le rail carte.
     */
    @EventListener @Async
    public void onPaymentReleased(PaymentReleasedEvent event) {
        Map<String, String> data = Map.of("type", "PAYMENT_RELEASED", "bidId", event.getBidId().toString());
        if (event.isMobileMoney()) {
            String amount = NotificationTexts.mobileMoneyAmount(event.getAmount(), event.getCurrency());
            var text = event.isDeposit()
                    ? NotificationTexts.mobileMoneyPayoutSentAtDeposit(messagesFor(event.getTravelerId()), amount)
                    : NotificationTexts.mobileMoneyPayoutSent(messagesFor(event.getTravelerId()), amount);
            notifyUser(event.getTravelerId(), text.title(), text.body(), data);
        } else {
            // Le voyageur voit ce qu'il touche (net), dans la devise du paiement.
            BigDecimal shown = event.getTravelerNet() != null ? event.getTravelerNet() : event.getAmount();
            String amount = NotificationTexts.amount(shown, event.getCurrency());
            var text = event.isDeposit()
                    ? NotificationTexts.paymentReleasedAtDeposit(messagesFor(event.getTravelerId()), amount)
                    : NotificationTexts.paymentReleased(messagesFor(event.getTravelerId()), amount);
            notifyCritical(event.getTravelerId(), text.title(), text.body(), data);
        }
        // Colis payé au dépôt : l'expéditeur apprend que son colis est déposé et que le transporteur est payé. Un
        // seul PaymentReleasedEvent par versement (finalisation unique) : une seule notification.
        if (event.isDeposit() && event.getSenderId() != null) {
            var forSender = NotificationTexts.depositPaidForSender(messagesFor(event.getSenderId()));
            notifyUser(event.getSenderId(), forSender.title(), forSender.body(), data);
        }
    }

    @EventListener @Async
    public void onDisputeOpened(DisputeOpenedEvent event) {
        // Colis déjà en litige pour un autre motif : les parties le savent, un second « Litige ouvert » ferait doublon.
        if (openDisputes != null && openDisputes.hasEarlierOpenDispute(event.getBidId(), event.getType())) {
            log.info("Colis {} déjà en litige : ouverture {} non notifiée", event.getBidId(), event.getType());
            return;
        }
        Map<String, String> data = Map.of("type", "DISPUTE_OPENED", "bidId", event.getBidId().toString());
        var forSender = NotificationTexts.disputeOpenedForSender(messagesFor(event.getSenderId()));
        var forTraveler = NotificationTexts.disputeOpenedForTraveler(messagesFor(event.getTravelerId()));
        notifyCritical(event.getSenderId(), forSender.title(), forSender.body(), data);
        notifyCritical(event.getTravelerId(), forTraveler.title(), forTraveler.body(), data);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    public void onDisputeResolved(DisputeResolvedEvent event) {
        // Un autre litige reste ouvert sur ce colis : « Litige résolu » attend le dernier.
        if (openDisputes != null && openDisputes.hasOtherOpenDispute(event.bidId(), event.disputeId())) {
            log.info("Colis {} encore en litige : résolution de {} non notifiée", event.bidId(), event.disputeId());
            return;
        }
        Map<String, String> data = disputeData(
                "DISPUTE_RESOLVED", event.disputeId(), event.bidId());
        notifyDisputeParties(event.senderId(), event.travelerId(), NotificationTexts::disputeResolved, data);
    }

    private Map<String, String> disputeData(String type, UUID disputeId, UUID bidId) {
        Map<String, String> data = new HashMap<>();
        data.put("type", type);
        data.put("disputeId", disputeId.toString());
        if (bidId != null) data.put("bidId", bidId.toString());
        return data;
    }

    /**
     * Notifie chaque partie présente avec SON propre texte, rendu dans SA propre langue :
     * {@code textFor} est rappelée une fois par destinataire (jamais un texte calculé une
     * fois et partagé), même si le contenu français/anglais est identique des deux côtés.
     */
    private void notifyDisputeParties(UUID senderId, UUID travelerId,
                                      java.util.function.Function<Messages, NotificationText> textFor,
                                      Map<String, String> data) {
        if (senderId != null) {
            var text = textFor.apply(messagesFor(senderId));
            notifyUser(senderId, text.title(), text.body(), data);
        }
        if (travelerId != null) {
            var text = textFor.apply(messagesFor(travelerId));
            notifyUser(travelerId, text.title(), text.body(), data);
        }
    }

    // Story 9.4 — Notification expéditeur : colis refusé
    @EventListener @Async
    public void onParcelRefused(ParcelRefusedEvent event) {
        var text = NotificationTexts.parcelRefused(messagesFor(event.getSenderId()), event.getReason());
        notifyUser(event.getSenderId(), text.title(), text.body(),
                Map.of("type", "PARCEL_REFUSED", "bidId", event.getBidId().toString()));
    }

    // Story 9.6 — Notification expéditeur : voyageur no-show
    @EventListener @Async
    public void onVoyageurNoShow(VoyageurNoShowEvent event) {
        var text = NotificationTexts.travelerNoShow(messagesFor(event.getSenderId()));
        notifyUser(event.getSenderId(), text.title(), text.body(),
                Map.of("type", "TRIP_CANCELLED", "bidId", event.getBidId().toString()));
    }

    // Trajet en cours — notif voyageur "Bon voyage"
    //
    // In-app seulement : aucune action n'est demandée et rien n'est annoncé que le voyageur
    // ignore — il sait qu'il part, c'est lui qui a saisi la date. Le rappel de scanner les QR
    // codes garde son utilité dans la boîte de réception, mais ne justifie pas d'interrompre.
    @EventListener @Async
    public void onAnnouncementInProgress(AnnouncementInProgressEvent event) {
        var text = NotificationTexts.tripInProgress(messagesFor(event.getTravelerId()));
        notifyUser(event.getTravelerId(), text.title(), text.body(),
                Map.of("type", "TRIP_IN_PROGRESS",
                       "announcementId", event.getAnnouncementId().toString()),
                false);
    }

    // Suivi voyageur : rappels de départ et d'arrivée, planifiés par TripPromptScheduler.
    // Push normal (pas critique, pas de SMS de repli) ; l'entrée du centre de notifications
    // reste si le push est coupé.
    @EventListener @Async
    public void onTripPromptDue(TripPromptDueEvent event) {
        boolean departure = event.kind() == TripPromptDueEvent.Kind.DEPARTURE;
        var messages = messagesFor(event.travelerId());
        var text = departure ? NotificationTexts.tripDeparturePrompt(messages)
                : NotificationTexts.tripArrivalPrompt(messages);
        notifyUser(event.travelerId(), text.title(), text.body(),
                Map.of("type", departure ? "TRIP_DEPARTURE_PROMPT" : "TRIP_ARRIVAL_PROMPT",
                       "announcementId", event.announcementId().toString()));
    }

    // Bid expiré au départ — notif expéditeur "Demande expirée"
    @EventListener @Async
    public void onBidExpiredOnDeparture(BidExpiredOnDepartureEvent event) {
        // Date limite de dépôt passée (FLUTTER-GA) : texte dédié, aux deux parties, porté par
        // BidHandoverDeadlinePassedEvent. « Le voyageur est parti » serait faux ici.
        if (!event.isTripDeparted()) return;
        var text = NotificationTexts.bidExpired(messagesFor(event.getSenderId()));
        notifyUser(event.getSenderId(), text.title(), text.body(),
                Map.of("type", "BID_EXPIRED",
                       "bidId", event.getBidId().toString()));
    }

    // Story 9.5 — Notification utilisateur : compte suspendu
    @EventListener @Async
    public void onUserSuspended(UserSuspendedEvent event) {
        var text = NotificationTexts.accountSuspended(messagesFor(event.getUserId()));
        notifyUser(event.getUserId(), text.title(), text.body(), Map.of("type", "ACCOUNT_SUSPENDED"));
    }

    // Messaging — new message notification (called by MessagingNotifyController)
    //
    // Renvoie l'UID Firebase du destinataire, ou null si l'expéditeur est inconnu.
    // La Cloud Function s'en sert pour créditer le compteur de non-lus quand elle
    // n'a pas pu déterminer le destinataire elle-même : la base est la source de
    // vérité des participants, le document Firestore n'en est qu'un reflet, et il
    // peut manquer.
    //
    // participantAId : colonne conversations.sender_id, soit l'expéditeur du colis
    // (SENDER_TRAVELER), soit son destinataire (RECIPIENT_TRAVELER, lot 3C). Seul
    // « l'autre participant » en est déduit ; le texte (« Message de … ») ne nomme aucun rôle.
    public String sendMessageNotification(UUID participantAId, UUID travelerId,
                                          String senderFirebaseUid, String preview,
                                          String conversationId) {
        return sendMessageNotification(participantAId, travelerId, senderFirebaseUid, preview,
                conversationId, false);
    }

    // pushMuted : le destinataire a mis ce fil en sourdine (FLUTTER-CM). Seul le push est
    // sauté ; toutes les autres gardes restent, et l'UID du destinataire est quand même
    // renvoyé pour que la Cloud Function crédite ses non-lus (la sourdine ne cache rien).
    public String sendMessageNotification(UUID participantAId, UUID travelerId,
                                          String senderFirebaseUid, String preview,
                                          String conversationId, boolean pushMuted) {
        // Message posté par la plateforme (FirestoreService.addSystemMessage) : aucune push
        // ici, volontairement. Chaque message système double un push déjà envoyé sur le même
        // fait — « Votre voyageur est arrivé » suit onTripArrived, « Connexion établie » suit
        // l'acceptation de l'offre. En notifier une seconde fois donnerait deux notifications
        // pour un seul évènement. Le compteur de non-lus, lui, est déjà crédité par la Cloud
        // Function à partir des participants du document Firestore.
        //
        // Ce cas passait par la branche « expéditeur inconnu » ci-dessous et journalisait un
        // WARN à chaque message système : un chemin normal qui ressemblait à une panne dans
        // Sentry (vu le 2026-09-25). Reconnu explicitement, en debug.
        if (SystemMessages.isSystemSender(senderFirebaseUid)) {
            log.debug("Message système sur {} : pas de push, l'évènement a le sien", conversationId);
            return null;
        }

        var senderUser = userRepository.findByFirebaseUid(senderFirebaseUid).orElse(null);

        if (senderUser == null) {
            log.warn("sendMessageNotification: unknown senderFirebaseUid={}", senderFirebaseUid);
            return null;
        }

        // publicDisplayName() : « Un utilisateur » ne permettait pas de savoir qui écrit
        // quand l'expéditeur du message n'a pas renseigné de prénom.
        String senderName = senderUser.publicDisplayName();
        UUID recipientId = senderUser.getId().equals(participantAId) ? travelerId : participantAId;

        // Fil masqué : ni push, ni UID renvoyé. La Cloud Function se sert de cet UID pour
        // créditer le compteur de non-lus ; le renvoyer ferait apparaître un badge pour un
        // message que le destinataire n'est pas censé voir.
        if (blockVisibility.isHidden(recipientId, senderUser.getId())) {
            log.debug("Notification supprimée : émetteur {} masqué pour {}", senderUser.getId(), recipientId);
            return null;
        }

        if (pushMuted) {
            log.debug("Push supprimé : conversation {} en sourdine pour {}", conversationId, recipientId);
            return firebaseUidOf(recipientId);
        }

        // Push seul, rien en base : la messagerie porte déjà son badge et sa liste,
        // une ligne de plus dans le feed ferait deux endroits à vider pour un même
        // message (refonte du sheet, 2026-09). L'aperçu est coupé au mot, jamais
        // au milieu, à la longueur que deux lignes tiennent.
        String truncated = NotificationCaps.truncateAtWord(preview, NotificationCaps.BODY_MAX);
        fcmService.sendToUser(recipientId, newMessageTitle(messagesFor(recipientId), senderName), truncated,
                Map.of("type", "NEW_MESSAGE", "conversationId", conversationId));

        return firebaseUidOf(recipientId);
    }

    private static String newMessageTitle(Messages m, String senderName) {
        // « Message from » (13) + un nom au maximum de shortDisplayName (16) dépasse
        // TITLE_MAX (28) : le français ("Message de ", 11) tient toujours, seul l'anglais
        // a besoin de cette borne — mais on l'applique dans les deux langues par cohérence
        // avec le reste du catalogue (jamais de titre au-delà du cap).
        return NotificationCaps.truncateAtWord(
                m.get("notification.new-message.title", NotificationCaps.shortDisplayName(senderName)),
                NotificationCaps.TITLE_MAX);
    }

    /**
     * Relance d'une conversation dont des messages ont été retenus par le délai de calme
     * ({@link PushThrottle}) et ne sont toujours pas lus. Même type et même identifiant que le push
     * d'un message : elle le remplace sur le téléphone, ouvre la même conversation et suit les mêmes
     * règles (réglage, nuit, plafond, nouveau délai de calme). Texte neutre, sans aperçu : le message
     * a pu être modifié ou supprimé entre-temps.
     */
    public void sendUnreadMessageReminder(UUID recipientId, UUID senderId, UUID conversationId) {
        // Le blocage a pu être posé pendant le délai.
        if (blockVisibility.isHidden(recipientId, senderId)) {
            return;
        }
        userRepository.findById(senderId).ifPresent(sender -> {
            Messages m = messagesFor(recipientId);
            fcmService.sendToUser(recipientId, newMessageTitle(m, sender.publicDisplayName()),
                    m.get("notification.message-reminder.body"),
                    Map.of("type", "NEW_MESSAGE", "conversationId", conversationId.toString()));
        });
    }

    private String firebaseUidOf(UUID userId) {
        return userRepository.findById(userId)
                .map(com.yadony.api.auth.UserEntity::getFirebaseUid)
                .orElse(null);
    }

    public void sendCardExpiringNotice(com.yadony.api.auth.UserEntity user) {
        var text = NotificationTexts.cardExpiring(messagesFor(user.getId()),
                user.getCommissionCardBrand(), user.getCommissionCardLast4());
        notifyUser(user.getId(), text.title(), text.body(), Map.of("type", "CARD_EXPIRING"));
    }

    /** Dernier rappel, le lendemain de l'expiration : même type, l'app ouvre le même écran. */
    public void sendCardExpiredNotice(com.yadony.api.auth.UserEntity user) {
        var text = NotificationTexts.cardExpired(messagesFor(user.getId()),
                user.getCommissionCardBrand(), user.getCommissionCardLast4());
        notifyUser(user.getId(), text.title(), text.body(), Map.of("type", "CARD_EXPIRING"));
    }
}
