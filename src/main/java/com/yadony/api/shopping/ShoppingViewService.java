package com.yadony.api.shopping;

import com.yadony.api.auth.DeclaredPhoneResolver;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.dto.ShoppingView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * l'expéditeur la lit (avec le nom sur le colis et le téléphone du voyageur) seulement quand le colis est
 * {@code ACCEPTED}, {@code HANDED_OVER}, {@code IN_TRANSIT} ou {@code ARRIVED}, donc transport payé et accepté ;
 * personne d'autre ne la lit. Aucune adresse n'est écrite dans un journal ni dans l'audit.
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
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final FirebaseContactService firebaseContact;
    private final DeclaredPhoneResolver declaredPhoneResolver;
    private final StorageService storage;
    private final AuditService auditService;
    private final TransactionTemplate newTransaction;

    public ShoppingViewService(ShoppingParcelRepository parcels, ShoppingOrderRepository orders,
                               AnnouncementRepository announcements, UserRepository users,
                               FirebaseContactService firebaseContact, DeclaredPhoneResolver declaredPhoneResolver,
                               StorageService storage, AuditService auditService,
                               PlatformTransactionManager transactionManager) {
        this.parcels = parcels;
        this.orders = orders;
        this.announcements = announcements;
        this.users = users;
        this.firebaseContact = firebaseContact;
        this.declaredPhoneResolver = declaredPhoneResolver;
        this.storage = storage;
        this.auditService = auditService;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Optional<ShoppingView> viewFor(BidEntity bid, boolean callerIsSender, boolean callerIsTraveler) {
        return parcels.findByBidId(bid.getId()).map(parcel -> toView(bid, parcel, callerIsSender, callerIsTraveler));
    }

    private ShoppingView toView(BidEntity bid, ShoppingParcelEntity parcel, boolean callerIsSender,
                                boolean callerIsTraveler) {
        boolean party = callerIsSender || callerIsTraveler;
        ShoppingView.ReceptionAddress address = null;
        if (hasAddress(parcel)) {
            if (callerIsTraveler) {
                address = address(parcel, null);
            } else if (callerIsSender && ADDRESS_VISIBLE_TO_SENDER.contains(bid.getStatus())
                    && markRevealed(bid, parcel)) {
                // L'écriture et l'audit passent avant le rendu : sans trace, pas d'adresse.
                address = address(parcel, travelerPhone(bid));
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
                parcel.getDeferredAt());
    }

    private static boolean hasAddress(ShoppingParcelEntity parcel) {
        return parcel.getConsentAt() != null && parcel.getReceptionStreet() != null;
    }

    private static ShoppingView.ReceptionAddress address(ShoppingParcelEntity parcel, String phone) {
        return new ShoppingView.ReceptionAddress(parcel.getReceptionLabel(), parcel.getReceptionStreet(),
                parcel.getReceptionExtra(), parcel.getReceptionPostalCode(), parcel.getReceptionCity(),
                parcel.getReceptionCountry(), parcel.getReceptionRecipientName(), phone);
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

    // ── Téléphone du voyageur ────────────────────────────────────────────────

    /**
     * Même source que {@code GET /bids/{id}/contact} : le numéro vérifié par SMS dans Firebase, sinon le numéro
     * déclaré. Null si le voyageur a masqué son numéro dans ses réglages (la messagerie reste ouverte), ou sans numéro.
     */
    private String travelerPhone(BidEntity bid) {
        UserEntity traveler = announcements.findById(bid.getAnnouncementId())
                .map(AnnouncementEntity::getTravelerId)
                .flatMap(users::findById)
                .orElse(null);
        if (traveler == null || traveler.isHidePhoneNumber()) {
            return null;
        }
        FirebaseContactService.Contact contact = firebaseContact.getContact(traveler.getFirebaseUid());
        if (contact == null) {
            return null;
        }
        if (contact.phoneNumber() != null && !contact.phoneNumber().isBlank()) {
            return contact.phoneNumber();
        }
        return declaredPhoneResolver.resolve(traveler, contact).number();
    }

    // ── Commandes et réception ───────────────────────────────────────────────

    private List<ShoppingView.OrderView> orderViews(UUID bidId) {
        return orders.findByBidIdOrderByCreatedAtAsc(bidId).stream()
                .map(order -> new ShoppingView.OrderView(order.getId(), order.getOrderNumber(), order.getAmount(),
                        order.getCurrency(), order.getExpectedDeliveryDate(), order.getTrackingUrl(),
                        order.getCaptureKey() == null || order.getCapturePurgedAt() != null
                                ? null : storage.generatePresignedUrl(order.getCaptureKey(), SIGNED_URL_TTL)))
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

    /** Photos de réception en URL signées d'une heure ; vide une fois les photos purgées. */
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
