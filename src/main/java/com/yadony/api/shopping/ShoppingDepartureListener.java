package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.AnnouncementInProgressEvent;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Départ du trajet ({@link AnnouncementInProgressEvent}, publié quand le trajet passe {@code IN_PROGRESS}, à l'heure
 * ou en avance) : un colis achat en ligne accepté que le voyageur n'a pas encore reçu est <b>reporté</b>. Il reste
 * {@code ACCEPTED} (ni expiré, ni annulé, ni absent) et s'annule sans frais ; les tâches automatiques l'ignorent.
 *
 * <p>Le report est porté par la fiche : {@code deferred_at} posé (la vérité du report, lue par
 * {@link ShoppingGateAdapter#isDeferred} et par la réception), {@code deferral_count + 1}, trajet d'origine, état
 * {@code DEFERRED} (un état {@code PROBLEM} est gardé : le voyageur a signalé un problème, qui reste à lever). Audit
 * {@code SHOPPING_DEFERRED} sans donnée personnelle, puis {@link ShoppingParcelDeferredEvent} (pushs aux deux, fin du
 * trajet si plus rien d'autre n'est à bord).
 *
 * <p>Idempotent : un colis déjà reporté ({@code deferred_at} posé : même événement rejoué, réception après le départ),
 * déjà reçu et remis (plus {@code ACCEPTED}) ou reçu ({@code RECEIVED}, {@code RECEIVED_DEFERRED}) n'est pas touché, le
 * compteur n'augmente donc jamais deux fois pour le même trajet. Le colis est relu sous son verrou, comme la réception
 * du voyageur, qui lit le même repère : l'une ou l'autre passe d'abord, jamais les deux à la fois.
 *
 * <p>Après le commit du départ, un colis par transaction ({@code REQUIRES_NEW}) : l'échec d'un colis n'empêche ni les
 * autres ni le départ déjà validé. Les demandes pas encore conclues ({@code PENDING}, {@code PAYMENT_ESCROWED},
 * {@code NEGOTIATING}, {@code AWAITING_PAYMENT}) gardent la règle d'expiration au départ. Sans condition sur le
 * drapeau {@code yadony.shopping.enabled} : un achat déjà accepté doit être reporté même si le drapeau est éteint
 * ensuite.
 */
@Component
public class ShoppingDepartureListener {

    /** États où le voyageur a déjà reçu l'achat (remis, ou reçu après report), ou le dossier est clos : rien à reporter. */
    private static final Set<ShoppingParcelState> NOTHING_TO_DEFER = EnumSet.of(ShoppingParcelState.RECEIVED,
            ShoppingParcelState.RECEIVED_DEFERRED, ShoppingParcelState.CLOSED);

    private static final Logger log = LoggerFactory.getLogger(ShoppingDepartureListener.class);

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate newTransaction;

    public ShoppingDepartureListener(BidRepository bids, ShoppingParcelRepository parcels, AuditService auditService,
                                     ApplicationEventPublisher events, PlatformTransactionManager transactionManager) {
        this.bids = bids;
        this.parcels = parcels;
        this.auditService = auditService;
        this.events = events;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTripDeparted(AnnouncementInProgressEvent event) {
        List<UUID> accepted = bids.findAcceptedShoppingBidIds(event.getAnnouncementId());
        for (UUID bidId : accepted) {
            try {
                newTransaction.executeWithoutResult(tx -> deferIfNotReceived(bidId, event));
            } catch (RuntimeException e) {
                // Jamais d'exception vers le départ déjà validé : les autres colis sont reportés, celui-ci le sera
                // à la réception du voyageur (trajet parti : reçu sans remise) ou par l'annulation de l'expéditeur.
                log.error("Shopping: report du colis {} au départ du trajet {} impossible : {}", bidId,
                        event.getAnnouncementId(), e.toString());
            }
        }
    }

    private void deferIfNotReceived(UUID bidId, AnnouncementInProgressEvent event) {
        BidEntity bid = bids.findByIdForUpdate(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.ACCEPTED || bid.getParcelKind() != ParcelKind.SHOPPING
                || !event.getAnnouncementId().equals(bid.getAnnouncementId())) {
            return;
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel == null || parcel.getDeferredAt() != null || NOTHING_TO_DEFER.contains(parcel.getState())) {
            return;
        }
        ShoppingParcelState previous = parcel.getState();
        parcel.setDeferredAt(LocalDateTime.now(ZoneOffset.UTC));
        parcel.setDeferralCount(parcel.getDeferralCount() + 1);
        parcel.setOriginAnnouncementId(event.getAnnouncementId());
        if (previous != ShoppingParcelState.PROBLEM) {
            parcel.setState(ShoppingParcelState.DEFERRED);
        }
        parcels.save(parcel);

        // Ni adresse, ni nom, ni marchand : l'audit est immuable.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("announcementId", event.getAnnouncementId().toString());
        payload.put("deferralCount", parcel.getDeferralCount());
        payload.put("previousState", previous.name());
        auditService.log("BID", bidId, "SHOPPING_DEFERRED", null, payload);
        events.publishEvent(new ShoppingParcelDeferredEvent(bidId, bid.getSenderId(), event.getTravelerId(),
                event.getAnnouncementId()));
    }
}
