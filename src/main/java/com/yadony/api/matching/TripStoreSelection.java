package com.yadony.api.matching;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;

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
        Side departure = departureStoreId == null ? null : claim(port, creatorId, departureStoreId);
        Side arrival = arrivalStoreId == null ? null : claim(port, creatorId, arrivalStoreId);
        return new Plan(true, departure, arrival, departure != null || arrival != null);
    }

    /**
     * Modification : un côté inchangé garde son magasin ET l'adresse copiée à l'époque (figée), un côté changé est
     * refusé une fois verrouillé — départ après la remise d'un premier colis ({@code remittedBids} &gt; 0, 409
     * {@code departure-store-locked}), arrivée après l'arrivée ou la livraison d'un colis ({@code arrivedBids} &gt; 0,
     * 409 {@code arrival-store-locked}). À appeler avant toute écriture sur le trajet.
     */
    static Plan forUpdate(TripStorePort port, AnnouncementEntity trip, UUID departureStoreId, UUID arrivalStoreId,
                          LongSupplier remittedBids, LongSupplier arrivedBids) {
        if (!port.enabled()) {
            return Plan.DISABLED;
        }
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

    private static Side claim(TripStorePort port, UUID companyId, UUID storeId) {
        TripStorePort.StoreAddress address = port.claim(companyId, storeId);
        return new Side(address.id(), address.addressLabel(), address.lat(), address.lng());
    }
}
