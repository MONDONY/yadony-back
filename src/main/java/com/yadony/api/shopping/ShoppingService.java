package com.yadony.api.shopping;

import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.shopping.dto.ReceptionConsentRequest;
import com.yadony.api.shopping.dto.ReceptionConsentResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Écritures du voyageur sur un colis achat en ligne. Pour l'instant : l'accord de réception (adresse chez lui où le
 * marchand livre l'achat, nom écrit sur le colis, case cochée), sans lequel il ne peut ni contre-proposer ni accepter
 * ({@code ShoppingGate.requireReceptionConsent}).
 */
@Service
public class ShoppingService {

    /** Tant que le colis n'est pas accepté, l'adresse reste modifiable (avant comme après le paiement). */
    private static final Set<BidStatus> CONSENT_EDITABLE = EnumSet.of(
            BidStatus.NEGOTIATING, BidStatus.PENDING, BidStatus.AWAITING_PAYMENT, BidStatus.PAYMENT_ESCROWED);

    private static final int STREET_MAX = 200;

    private final ShoppingProperties properties;
    private final ShoppingParcelRepository parcels;
    private final BidRepository bids;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final PickupAddressRepository pickupAddresses;
    private final AuditService auditService;

    public ShoppingService(ShoppingProperties properties, ShoppingParcelRepository parcels, BidRepository bids,
                           AnnouncementRepository announcements, UserRepository users,
                           PickupAddressRepository pickupAddresses, AuditService auditService) {
        this.properties = properties;
        this.parcels = parcels;
        this.bids = bids;
        this.announcements = announcements;
        this.users = users;
        this.pickupAddresses = pickupAddresses;
        this.auditService = auditService;
    }

    /**
     * Enregistre (ou remplace) l'accord de réception du voyageur du trajet. Refus : 404 {@code feature-disabled},
     * {@code user-not-found}, {@code bid-not-found}, {@code shopping-parcel-not-found} (colis ordinaire),
     * {@code shopping-pickup-address-not-found} (carnet d'un autre) ; 403 (pas le voyageur du trajet) ;
     * 409 {@code shopping-consent-locked} (colis déjà accepté ou clos) ; 422
     * {@code shopping-reception-address-required}.
     */
    @Transactional
    public ReceptionConsentResponse recordConsent(UUID bidId, String firebaseUid, ReceptionConsentRequest request) {
        properties.requireEnabled();
        UUID userId = users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        // Verrou du colis : sérialise l'accord avec l'acceptation du voyageur (qui relit l'accord sous le même verrou).
        BidEntity bid = bids.findByIdForUpdate(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        UUID travelerId = announcements.findById(bid.getAnnouncementId())
                .map(trip -> trip.getTravelerId()).orElse(null);
        if (!userId.equals(travelerId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.autorise-effectuer-action");
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-parcel-not-found",
                        "problem.shopping-parcel-not-found"));
        if (!CONSENT_EDITABLE.contains(bid.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-consent-locked",
                    "problem.shopping-consent-locked");
        }

        boolean fromAddressBook = request.pickupAddressId() != null;
        if (fromAddressBook) {
            copyFromAddressBook(parcel, userId, request.pickupAddressId());
        } else {
            copyFromRequest(parcel, request);
        }
        parcel.setReceptionRecipientName(request.recipientName().strip());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        parcel.setConsentAt(now);
        if (parcel.getState() == ShoppingParcelState.AWAITING_CONSENT) {
            parcel.setState(ShoppingParcelState.CONSENTED);
        }
        parcels.save(parcel);

        // Jamais d'adresse, de nom ni de téléphone dans l'audit : il est immuable.
        auditService.log("BID", bidId, "SHOPPING_RECEPTION_CONSENTED", userId, Map.of(
                "announcementId", bid.getAnnouncementId().toString(),
                "bidStatus", bid.getStatus().name(),
                "source", fromAddressBook ? "ADDRESS_BOOK" : "MANUAL"));
        return new ReceptionConsentResponse(bidId, parcel.getState().name(), now);
    }

    private void copyFromAddressBook(ShoppingParcelEntity parcel, UUID userId, UUID pickupAddressId) {
        PickupAddressEntity address = pickupAddresses.findByUserIdAndId(userId, pickupAddressId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-pickup-address-not-found",
                        "problem.shopping-pickup-address-not-found"));
        parcel.setReceptionLabel(address.getLabel());
        parcel.setReceptionStreet(truncate(address.getStreet(), STREET_MAX));
        parcel.setReceptionExtra(blankToNull(address.getFloorApartment()));
        parcel.setReceptionPostalCode(address.getPostalCode());
        parcel.setReceptionCity(address.getCity());
        parcel.setReceptionCountry(address.getCountry());
    }

    private void copyFromRequest(ShoppingParcelEntity parcel, ReceptionConsentRequest request) {
        if (isBlank(request.street()) || isBlank(request.postalCode()) || isBlank(request.city())
                || isBlank(request.country())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "shopping-reception-address-required", "problem.shopping-reception-address-required");
        }
        parcel.setReceptionLabel(blankToNull(request.label()));
        parcel.setReceptionStreet(request.street().strip());
        parcel.setReceptionExtra(blankToNull(request.extra()));
        parcel.setReceptionPostalCode(request.postalCode().strip());
        parcel.setReceptionCity(request.city().strip());
        parcel.setReceptionCountry(request.country().strip().toUpperCase(java.util.Locale.ROOT));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String blankToNull(String value) {
        return isBlank(value) ? null : value.strip();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
