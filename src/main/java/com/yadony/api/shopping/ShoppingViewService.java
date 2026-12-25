package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.dto.ShoppingView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Ce que chaque partie lit de la fiche d'un colis achat en ligne ({@code ShoppingGate#viewFor}).
 *
 * <p>Règle de confidentialité, seul endroit du back où l'adresse sort : le voyageur du trajet lit toujours la sienne ;
 * l'expéditeur la lit (avec le nom sur le colis) seulement quand le colis est {@code ACCEPTED}, {@code HANDED_OVER},
 * {@code IN_TRANSIT} ou {@code ARRIVED}, donc transport payé et accepté, et seulement à la lecture du colis : une liste
 * ne la porte jamais et ne la révèle pas. Personne d'autre ne la lit. Aucune adresse n'est écrite dans un journal ni
 * dans l'audit. Le téléphone du voyageur n'est jamais servi ici : sa seule sortie est {@code GET /bids/{id}/contact}
 * (auditée, réglage « masquer mon numéro » respecté).
 *
 * <p>Carton orphelin : la date du signalement est servie aux deux parties, le bouton « Je l'ai reçu »
 * ({@code strayDeclarable}) au seul voyageur du trajet, selon la règle de la déclaration ({@link ShoppingStrayRules}).
 *
 * <p>Panier : le lien, la capture (URL signée d'une heure) et les articles de la sélection (photo en URL signée d'une
 * heure) sont servis aux deux parties dès la demande, à tout statut, dans une liste comme au détail (aucune donnée
 * personnelle), pour que le voyageur voie ce qu'il recevra avant d'accepter. Jamais à un tiers.
 *
 * <p>La première révélation à l'expéditeur pose {@code address_revealed_at} et écrit l'audit
 * {@code SHOPPING_ADDRESS_REVEALED} avant que l'adresse ne soit rendue. La lecture d'un colis tourne en transaction en
 * lecture seule, où rien ne s'écrit : l'écriture part alors dans sa propre transaction ({@code REQUIRES_NEW}), sans
 * quoi elle échouerait ou se perdrait. Dans une transaction en écriture, elle rejoint celle de l'appelant (un
 * {@code REQUIRES_NEW} y attendrait un verrou que l'appelant garde) ; la mise à jour en bloc ne passant pas par le
 * contexte de persistance, l'entité gérée reçoit aussi l'horodatage, sans quoi un flush ultérieur de l'appelant
 * réécrirait NULL. La pose est une mise à jour conditionnelle ({@code WHERE address_revealed_at IS NULL}) : un seul
 * appel gagne, l'audit est donc écrit une seule fois même sous lectures simultanées.
 *
 * <p>Si l'écriture échoue, la lecture ne tombe pas en 500 et ne montre pas l'adresse : la fiche est rendue sans
 * adresse, un WARN (identifiant du colis seul) est journalisé, et la révélation sera retentée à la lecture suivante.
 * Réserve : dans une transaction en écriture de l'appelant, un échec de l'écriture peut marquer cette transaction
 * en annulation seule (l'insertion d'audit y rejoint la transaction) ; la lecture, elle, n'échoue pas ici.
 */
@Service
public class ShoppingViewService {

    private static final Logger log = LoggerFactory.getLogger(ShoppingViewService.class);

    /** Statuts où l'expéditeur lit l'adresse : transport payé et colis accepté, jusqu'à l'arrivée. */
    static final Set<BidStatus> ADDRESS_VISIBLE_TO_SENDER = EnumSet.of(
            BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    /** Durée de validité des URL signées de photos et de captures, comme les photos de suivi. */
    static final Duration SIGNED_URL_TTL = Duration.ofHours(1);

    private final ShoppingParcelRepository parcels;
    private final ShoppingOrderRepository orders;
    private final ShoppingParcelItemRepository items;
    private final StorageService storage;
    private final AuditService auditService;
    private final TransactionTemplate newTransaction;
    private ShoppingNextTrips nextTrips;

    public ShoppingViewService(ShoppingParcelRepository parcels, ShoppingOrderRepository orders,
                               ShoppingParcelItemRepository items, StorageService storage, AuditService auditService,
                               PlatformTransactionManager transactionManager) {
        this.parcels = parcels;
        this.orders = orders;
        this.items = items;
        this.storage = storage;
        this.auditService = auditService;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Prochains voyages d'un achat resté à quai ; absents des tests qui construisent la vue à la main. */
    @Autowired
    void setNextTrips(ShoppingNextTrips nextTrips) {
        this.nextTrips = nextTrips;
    }

    /**
     * @param singleBid lecture d'un colis isolé : seule à servir l'adresse à l'expéditeur (et à la révéler) ; une liste
     *                  porte tout le reste
     */
    public Optional<ShoppingView> viewFor(BidEntity bid, boolean callerIsSender, boolean callerIsTraveler,
                                          boolean singleBid) {
        return parcels.findByBidId(bid.getId())
                .map(parcel -> toView(bid, parcel, callerIsSender, callerIsTraveler, singleBid));
    }

    private ShoppingView toView(BidEntity bid, ShoppingParcelEntity parcel, boolean callerIsSender,
                                boolean callerIsTraveler, boolean singleBid) {
        boolean party = callerIsSender || callerIsTraveler;
        ShoppingView.ReceptionAddress address = null;
        if (hasAddress(parcel)) {
            if (callerIsTraveler) {
                address = address(parcel);
            } else if (callerIsSender && singleBid && ADDRESS_VISIBLE_TO_SENDER.contains(bid.getStatus())
                    && markRevealed(bid, parcel)) {
                // L'écriture et l'audit passent avant le rendu : sans trace, pas d'adresse.
                address = address(parcel);
            }
        }
        return new ShoppingView(
                parcel.getState().name(),
                parcel.getMerchantCode(),
                parcel.getMerchantName(),
                parcel.getExpectedDeliveryDate(),
                parcel.getConsentAt() != null,
                address,
                party ? orderViews(bid.getId()) : List.of(),
                party ? receptionView(parcel) : null,
                parcel.getDeferredAt(),
                party ? parcel.getStrayArrivalAt() : null,
                callerIsTraveler && ShoppingStrayRules.declarable(bid, parcel),
                party ? parcel.getCartUrl() : null,
                party ? cartCaptureUrl(parcel) : null,
                party ? itemViews(bid.getId()) : List.of(),
                parcel.getPurchaser())
                .withNextTrip(party ? nextTripView(bid, parcel, singleBid) : null);
    }

    /** Achat accepté resté à quai : choix de l'expéditeur, et date du prochain voyage possible à la lecture d'un colis. */
    private ShoppingView.NextTripView nextTripView(BidEntity bid, ShoppingParcelEntity parcel, boolean singleBid) {
        if (parcel.getDeferredAt() == null || bid.getStatus() != BidStatus.ACCEPTED) {
            return null;
        }
        return new ShoppingView.NextTripView(parcel.getWaitNextTripAt(),
                singleBid && nextTrips != null ? nextTrips.nextDeparture(bid, parcel) : null);
    }

    /**
     * Articles de la sélection, dans leur ordre, avec leur quantité et leurs précisions ; photo en URL signée d'une heure,
     * rien sans photo ou une fois purgée.
     */
    private List<ShoppingView.ItemView> itemViews(UUID bidId) {
        return items.findByBidIdOrderByPositionAsc(bidId).stream()
                .map(item -> new ShoppingView.ItemView(item.getId(), item.getPosition(), item.getName(),
                        item.getPriceAmount(), item.getPriceCurrency(), item.getProductUrl(), itemImageUrl(item),
                        item.getQuantity(), item.getOptions(), item.getMerchantCode()))
                .toList();
    }

    private String itemImageUrl(ShoppingParcelItemEntity item) {
        String key = item.getImageKey();
        if (key == null || key.isBlank() || item.getImagePurgedAt() != null) {
            return null;
        }
        return storage.generatePresignedUrl(key.strip(), SIGNED_URL_TTL);
    }

    /** Capture du panier en URL signée d'une heure ; rien sans capture ou une fois purgée. */
    private String cartCaptureUrl(ShoppingParcelEntity parcel) {
        String key = parcel.getCartCaptureKey();
        if (key == null || key.isBlank() || parcel.getCartCapturePurgedAt() != null) {
            return null;
        }
        return storage.generatePresignedUrl(key.strip(), SIGNED_URL_TTL);
    }

    private static boolean hasAddress(ShoppingParcelEntity parcel) {
        return parcel.getConsentAt() != null && parcel.getReceptionStreet() != null;
    }

    private static ShoppingView.ReceptionAddress address(ShoppingParcelEntity parcel) {
        return new ShoppingView.ReceptionAddress(parcel.getReceptionLabel(), parcel.getReceptionStreet(),
                parcel.getReceptionExtra(), parcel.getReceptionPostalCode(), parcel.getReceptionCity(),
                parcel.getReceptionCountry(), parcel.getReceptionRecipientName(), parcel.getReceptionPhone());
    }

    // ── Première révélation ──────────────────────────────────────────────────

    /**
     * Pose et audite la première révélation. Vrai quand l'adresse peut être rendue (révélation écrite, perdue face à
     * une lecture simultanée, ou déjà faite) ; faux quand l'écriture échoue (mise à jour, audit ou obtention de la
     * transaction) : la lecture n'échoue alors pas, elle rend la fiche sans adresse, et un WARN ne porte que
     * l'identifiant du colis (l'exception peut citer une donnée, elle n'est pas journalisée).
     */
    private boolean markRevealed(BidEntity bid, ShoppingParcelEntity parcel) {
        if (parcel.getAddressRevealedAt() != null) {
            return true;
        }
        try {
            Runnable write = () -> {
                LocalDateTime at = LocalDateTime.now(ZoneOffset.UTC);
                int won = parcels.markAddressRevealed(parcel.getId(), at);
                if (won == 1) {
                    // La mise à jour en bloc ne touche pas le contexte de persistance : sans cette ligne, l'entité
                    // gérée garderait NULL et un flush ultérieur de la transaction de l'appelant l'écrirait en base.
                    // Posée AVANT l'audit : un flush déclenché par l'insertion d'audit verrait déjà l'horodatage.
                    parcel.setAddressRevealedAt(at);
                    // Jamais d'adresse, de nom ni de téléphone dans l'audit : il est immuable.
                    auditService.log("BID", bid.getId(), "SHOPPING_ADDRESS_REVEALED", bid.getSenderId(), Map.of(
                            "announcementId", bid.getAnnouncementId().toString(),
                            "bidStatus", bid.getStatus().name()));
                }
            };
            boolean writable = TransactionSynchronizationManager.isActualTransactionActive()
                    && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
            if (writable) {
                write.run();
            } else {
                newTransaction.executeWithoutResult(tx -> write.run());
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Shopping: révélation de l'adresse du colis {} impossible, fiche rendue sans adresse", bid.getId());
            return false;
        }
    }

    // ── Commandes et réception ───────────────────────────────────────────────

    private List<ShoppingView.OrderView> orderViews(UUID bidId) {
        return orders.findByBidIdOrderByCreatedAtAsc(bidId).stream()
                .map(order -> new ShoppingView.OrderView(order.getId(),
                        order.getOrderNumber() == null ? "" : order.getOrderNumber(), order.getAmount(),
                        order.getCurrency(), order.getExpectedDeliveryDate(), order.getTrackingUrl(),
                        order.getCaptureKey() == null || order.getCapturePurgedAt() != null
                                ? null : storage.generatePresignedUrl(order.getCaptureKey(), SIGNED_URL_TTL),
                        order.getCreatedAt()))
                .toList();
    }

    private ShoppingView.ReceptionView receptionView(ShoppingParcelEntity parcel) {
        if (parcel.getReceivedAt() == null && parcel.getReceivedConform() == null
                && parcel.getProblemReason() == null) {
            return null;
        }
        return new ShoppingView.ReceptionView(parcel.getReceivedAt(), parcel.getReceivedWeightKg(),
                photoUrls(parcel), parcel.getReceivedConform(), parcel.getProblemReason(),
                parcel.getProblemComment());
    }

    /**
     * Photos de réception en URL signées d'une heure, toutes celles envoyées (problème signalé compris), dans l'ordre ;
     * vide une fois les photos purgées.
     */
    private List<String> photoUrls(ShoppingParcelEntity parcel) {
        String keys = parcel.getReceivedPhotoKeys();
        if (keys == null || keys.isBlank() || parcel.getPhotosPurgedAt() != null) {
            return List.of();
        }
        return Arrays.stream(keys.split(","))
                .map(String::strip)
                .filter(key -> !key.isEmpty())
                .map(key -> storage.generatePresignedUrl(key, SIGNED_URL_TTL))
                .toList();
    }
}
