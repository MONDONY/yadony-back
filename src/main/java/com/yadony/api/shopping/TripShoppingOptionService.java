package com.yadony.api.shopping;

import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.CancellationGuard;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.ShoppingGate;
import com.yadony.api.shopping.dto.TripShoppingOptionRequest;
import com.yadony.api.shopping.dto.TripShoppingOptionResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * « Je reçois des achats en ligne » (Shopping en 3 étapes, lot 3) : le voyageur dit une seule fois, sur son trajet, où il
 * reçoit les achats, à quel nom, à quel numéro et jusqu'à quel poids. À une demande, l'app enregistre
 * l'accord de réception avec ce réglage ({@link ShoppingService#recordConsent}) : il ne reste que oui ou non.
 *
 * <p>Sous-ressource du trajet, et non champs de sa modification : un trajet avec un colis accepté n'est plus modifiable
 * (409 {@code modification-impossible}), l'option si, et une ancienne app qui modifie le trajet n'y touche pas.
 *
 * <p>L'adresse, le nom et le numéro ne sortent que vers le voyageur du trajet, jamais dans l'audit ni un journal.
 */
@Service
public class TripShoppingOptionService {

    private static final Set<AnnouncementStatus> OPEN =
            EnumSet.of(AnnouncementStatus.DRAFT, AnnouncementStatus.ACTIVE, AnnouncementStatus.FULL);

    private final ShoppingGate gate;
    private final AnnouncementRepository announcements;
    private final PickupAddressRepository pickupAddresses;
    private final UserRepository users;
    private final AuditService auditService;
    private Clock clock = Clock.systemUTC();

    public TripShoppingOptionService(ShoppingGate gate, AnnouncementRepository announcements,
                                     PickupAddressRepository pickupAddresses, UserRepository users,
                                     AuditService auditService) {
        this.gate = gate;
        this.announcements = announcements;
        this.pickupAddresses = pickupAddresses;
        this.users = users;
        this.auditService = auditService;
    }

    /** Horloge des tests. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Réglage du trajet. Refus : 404 {@code feature-disabled}, {@code user-not-found}, {@code announcement-not-found} ;
     * 403 (trajet d'un autre).
     */
    @Transactional(readOnly = true)
    public TripShoppingOptionResponse get(UUID announcementId, String firebaseUid) {
        UUID travelerId = traveler(firebaseUid);
        return response(ownTrip(announcementId, travelerId), travelerId);
    }

    /** Dernier réglage du voyageur, tous trajets confondus, à reprendre au trajet suivant ; vide s'il n'y en a pas. */
    @Transactional(readOnly = true)
    public Optional<TripShoppingOptionResponse> last(String firebaseUid) {
        UUID travelerId = traveler(firebaseUid);
        return announcements.findFirstByTravelerIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(travelerId)
                .map(trip -> response(trip, travelerId));
    }

    /**
     * Allume (ou change) l'option, ou l'éteint en gardant son réglage. Éteinte sur un trajet jamais réglé (publication) :
     * il reprend le dernier réglage du voyageur, éteint, qui devient le dernier choix ({@link #last}). Refus, en plus de ceux de {@link #get} : 409
     * {@code shopping-option-locked} (trajet parti ou clos). Pour allumer : 422 {@code shopping-air-only},
     * {@code shopping-store-trip-not-supported}, {@code shopping-reception-address-required} (sans adresse),
     * {@code validation} (nom vide ou porteur d'un caractère de contrôle) ; 404
     * {@code shopping-pickup-address-not-found} (adresse hors de son carnet).
     */
    @Transactional
    public TripShoppingOptionResponse save(UUID announcementId, String firebaseUid, TripShoppingOptionRequest request) {
        UUID travelerId = traveler(firebaseUid);
        // Verrou de ligne d'abord, comme la modification du trajet : elle réécrit toutes les colonnes.
        announcements.lockForUpdate(announcementId);
        AnnouncementEntity trip = ownTrip(announcementId, travelerId);
        if (!open(trip)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-option-locked",
                    "problem.shopping-option-locked");
        }
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        if (Boolean.TRUE.equals(request.enabled())) {
            enable(trip, travelerId, request, now);
        } else {
            if (trip.getShoppingOptionAt() == null) {
                announcements.findFirstByTravelerIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(travelerId)
                        .ifPresent(trip::copyShoppingOptionFrom);
            }
            trip.disableShoppingOption(now);
        }
        announcements.save(trip);

        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("enabled", trip.isShoppingEnabled());
        if (trip.isShoppingEnabled() && trip.getShoppingMaxKg() != null) {
            audit.put("maxKg", trip.getShoppingMaxKg().toPlainString());
        }
        auditService.log("ANNOUNCEMENT", trip.getId(), "SHOPPING_OPTION_CHANGED", travelerId, audit);
        return response(trip, travelerId);
    }

    private void enable(AnnouncementEntity trip, UUID travelerId, TripShoppingOptionRequest request,
                        LocalDateTime now) {
        if (!trip.isShoppingOptionPossible()) {
            String code = trip.getDepartureStoreId() != null ? "shopping-store-trip-not-supported" : "shopping-air-only";
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, code, "problem." + code);
        }
        if (request.pickupAddressId() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "shopping-reception-address-required", "problem.shopping-reception-address-required");
        }
        String recipientName = ShoppingInputs.visibleText(request.recipientName());
        if (recipientName.isEmpty() || ShoppingInputs.hasControlCharacter(recipientName)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "validation",
                    "problem.validation", Map.of("violations", Map.of("recipientName", "invalid")));
        }
        String phone = ShoppingInputs.deliveryPhoneOrNull(request.phone());
        PickupAddressEntity address = pickupAddresses.findByUserIdAndId(travelerId, request.pickupAddressId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND,
                        "shopping-pickup-address-not-found", "problem.shopping-pickup-address-not-found"));
        trip.setShoppingOption(request.maxKg(), address.getId(), recipientName, phone, now);
    }

    private UUID traveler(String firebaseUid) {
        gate.requireEnabledFor(firebaseUid);
        return users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
    }

    private AnnouncementEntity ownTrip(UUID announcementId, UUID travelerId) {
        AnnouncementEntity trip = announcements.findById(announcementId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
        if (!travelerId.equals(trip.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.autorise-effectuer-action");
        }
        return trip;
    }

    private boolean open(AnnouncementEntity trip) {
        return OPEN.contains(trip.getStatus()) && !CancellationGuard.hasDeparted(trip, clock);
    }

    private TripShoppingOptionResponse response(AnnouncementEntity trip, UUID travelerId) {
        PickupAddressEntity address = trip.getShoppingPickupAddressId() == null ? null
                : pickupAddresses.findByUserIdAndId(travelerId, trip.getShoppingPickupAddressId()).orElse(null);
        return TripShoppingOptionResponse.of(trip, open(trip) && trip.isShoppingOptionPossible(), address);
    }
}
