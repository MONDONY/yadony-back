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
 * {@code REQUIRES_NEW} y attendrait un verrou que l'appelant garde). La pose est une mise à jour conditionnelle
 * ({@code WHERE address_revealed_at IS NULL}) : un seul appel gagne, l'audit est donc écrit une seule fois même sous
 * lectures simultanées.
 */
@Service
public class ShoppingViewService {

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
            } else if (callerIsSender && ADDRESS_VISIBLE_TO_SENDER.contains(bid.getStatus())) {
                // L'écriture et l'audit passent avant le rendu : sans trace, pas d'adresse.
                markRevealed(bid, parcel);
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

    private void markRevealed(BidEntity bid, ShoppingParcelEntity parcel) {
        if (parcel.getAddressRevealedAt() != null) {
            return;
        }
        Runnable write = () -> {
            int won = parcels.markAddressRevealed(parcel.getId(), LocalDateTime.now(ZoneOffset.UTC));
            if (won == 1) {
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
