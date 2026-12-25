package com.yadony.api.shopping.dto;

import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.matching.AnnouncementEntity;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * « Je reçois des achats en ligne », lue par le seul voyageur du trajet.
 *
 * @param enabled         option allumée
 * @param available       ce trajet peut recevoir des achats : en avion, sans magasin de départ, ouvert et pas parti
 * @param maxKg           poids maximum d'une commande ; null = aucun
 * @param pickupAddressId adresse du carnet ; null si jamais réglée ou supprimée du carnet depuis
 * @param address         cette adresse, à montrer ; null avec {@code pickupAddressId}
 * @param recipientName   nom écrit sur le colis ; null si jamais réglé
 * @param phone           numéro que le livreur appellera (E.164) ; null si le voyageur n'en donne pas
 */
public record TripShoppingOptionResponse(boolean enabled, boolean available, BigDecimal maxKg, UUID pickupAddressId,
                                         Address address, String recipientName, String phone) {

    public record Address(String label, String street, String extra, String postalCode, String city, String country) {

        @Override
        public String toString() {
            return "Address[masquée]";
        }
    }

    /** @param address adresse du carnet du voyageur, null si elle n'y est plus */
    public static TripShoppingOptionResponse of(AnnouncementEntity trip, boolean available,
                                                PickupAddressEntity address) {
        return new TripShoppingOptionResponse(trip.isShoppingEnabled(), available, trip.getShoppingMaxKg(),
                address == null ? null : address.getId(),
                address == null ? null : new Address(address.getLabel(), address.getStreet(),
                        address.getFloorApartment(), address.getPostalCode(), address.getCity(), address.getCountry()),
                trip.getShoppingRecipientName(), trip.getShoppingPhone());
    }

    /** Sans le nom, le numéro ni l'adresse : cette réponse peut être citée par un journal. */
    @Override
    public String toString() {
        return "TripShoppingOptionResponse[enabled=" + enabled + ", available=" + available + ", maxKg=" + maxKg + "]";
    }
}
