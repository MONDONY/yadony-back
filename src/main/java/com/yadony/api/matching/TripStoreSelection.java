package com.yadony.api.matching;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Magasins de départ et d'arrivée choisis pour un trajet de société (création ou modification). En deux temps :
 * le plan ({@link #forCreate} / {@link #forUpdate}) contrôle tout avant la moindre écriture (verrous de modification,
 * société, magasin ACTIVE de la société, sous le verrou de la ligne société), puis {@link Plan#applyTo} pose les
 * magasins et recopie leur adresse APRÈS que l'adresse libre de la requête a été écrite : pour un côté avec magasin,
 * l'adresse envoyée par le client est ignorée. Drapeau éteint : les identifiants sont ignorés, rien n'est touché.
 */
final class TripStoreSelection {

    private TripStoreSelection() {
    }

    /** Côté avec magasin : identifiant et adresse à poser sur le trajet. */
    record Side(UUID storeId, String label, BigDecimal lat, BigDecimal lng) {}

    /**
     * @param enabled  drapeau allumé : {@link #applyTo} écrit les deux côtés (nul = sans magasin)
     * @param changed  un magasin est posé, retiré ou remplacé (audit {@code TRIP_STORES_CHANGED})
     */
    record Plan(boolean enabled, Side departure, Side arrival, boolean changed) {

        static final Plan DISABLED = new Plan(false, null, null, false);

        void applyTo(AnnouncementEntity a) {
            if (!enabled) {
                return;
            }
            a.setDepartureStoreId(departure == null ? null : departure.storeId());
            if (departure != null) {
                a.setPickupAddressLabel(departure.label());
                a.setPickupLat(departure.lat());
                a.setPickupLng(departure.lng());
            }
            a.setArrivalStoreId(arrival == null ? null : arrival.storeId());
            if (arrival != null) {
                a.setDeliveryAddressLabel(arrival.label());
                a.setDeliveryLat(arrival.lat());
                a.setDeliveryLng(arrival.lng());
            }
        }
    }

    static Plan forCreate(TripStorePort port, UUID creatorId, UUID departureStoreId, UUID arrivalStoreId) {
        if (!port.enabled()) {
            return Plan.DISABLED;
        }
        // Les deux magasins d'une même société : une seule vérification de la société et un seul verrou.
        List<UUID> storeIds = Stream.of(departureStoreId, arrivalStoreId).filter(Objects::nonNull).toList();
        List<TripStorePort.StoreAddress> addresses = storeIds.isEmpty() ? List.of()
                : port.claimAll(creatorId, storeIds);
        Side departure = departureStoreId == null ? null : side(addresses.get(0));
        Side arrival = arrivalStoreId == null ? null : side(addresses.get(addresses.size() - 1));
        return new Plan(true, departure, arrival, departure != null || arrival != null);
    }

    /**
     * Modification. Pour chaque côté : identifiant absent (null) et pas de retrait demandé = côté INCHANGÉ (une
     * ancienne app renvoie un PUT complet sans champ magasin, elle ne doit rien retirer) ; identifiant égal à
     * l'actuel = inchangé ; identifiant différent = changement ; {@code remove} = retrait explicite ; {@code remove}
     * avec un identifiant = 422 {@code store-selection-conflict}. Un côté inchangé garde son magasin ET l'adresse
     * copiée à l'époque (figée), sans consulter les verrous. Un côté changé ou retiré est refusé une fois verrouillé — départ après la remise d'un premier colis ({@code remittedBids} &gt; 0, 409
     * {@code departure-store-locked}), arrivée après l'arrivée ou la livraison d'un colis ({@code arrivedBids} &gt; 0,
     * 409 {@code arrival-store-locked}). À appeler avant toute écriture sur le trajet.
     */
    static Plan forUpdate(TripStorePort port, AnnouncementEntity trip, UUID requestedDepartureStoreId,
                          boolean removeDepartureStore, UUID requestedArrivalStoreId, boolean removeArrivalStore,
                          LongSupplier remittedBids, LongSupplier arrivedBids) {
        if (!port.enabled()) {
            return Plan.DISABLED;
        }
        UUID departureStoreId = target(trip.getDepartureStoreId(), requestedDepartureStoreId, removeDepartureStore);
        UUID arrivalStoreId = target(trip.getArrivalStoreId(), requestedArrivalStoreId, removeArrivalStore);
        boolean departureChanged = !Objects.equals(trip.getDepartureStoreId(), departureStoreId);
        boolean arrivalChanged = !Objects.equals(trip.getArrivalStoreId(), arrivalStoreId);
        if (departureChanged && remittedBids.getAsLong() > 0) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "departure-store-locked",
                    "problem.departure-store-locked");
        }
        if (arrivalChanged && arrivedBids.getAsLong() > 0) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "arrival-store-locked",
                    "problem.arrival-store-locked");
        }
        Side departure = departureStoreId == null ? null
                : departureChanged ? claim(port, trip.getTravelerId(), departureStoreId)
                : new Side(departureStoreId, trip.getPickupAddressLabel(), trip.getPickupLat(), trip.getPickupLng());
        Side arrival = arrivalStoreId == null ? null
                : arrivalChanged ? claim(port, trip.getTravelerId(), arrivalStoreId)
                : new Side(arrivalStoreId, trip.getDeliveryAddressLabel(), trip.getDeliveryLat(), trip.getDeliveryLng());
        return new Plan(true, departure, arrival, departureChanged || arrivalChanged);
    }

    /** Magasin voulu pour un côté : retiré, inchangé (identifiant absent) ou celui demandé. */
    private static UUID target(UUID current, UUID requested, boolean remove) {
        if (remove && requested != null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "store-selection-conflict",
                    "problem.store-selection-conflict");
        }
        if (remove) {
            return null;
        }
        return requested == null ? current : requested;
    }

    private static Side claim(TripStorePort port, UUID companyId, UUID storeId) {
        return side(port.claim(companyId, storeId));
    }

    private static Side side(TripStorePort.StoreAddress address) {
        return new Side(address.id(), address.addressLabel(), address.lat(), address.lng());
    }
}
