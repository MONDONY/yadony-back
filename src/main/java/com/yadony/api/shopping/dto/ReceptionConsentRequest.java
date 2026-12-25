package com.yadony.api.shopping.dto;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Accord de réception du voyageur : où l'achat de l'expéditeur arrive chez lui, et le nom écrit sur le colis. Soit
 * {@code pickupAddressId} (une adresse de son carnet, copiée), soit les champs d'adresse ({@code street},
 * {@code postalCode}, {@code city} et {@code country} obligatoires, contrôlés par le service : 422
 * {@code shopping-reception-address-required}). {@code phone} : numéro que le livreur du marchand appellera, choisi par
 * le voyageur, facultatif (422 {@code shopping-invalid-phone} s'il n'est pas international). {@code consent} doit être
 * vrai (case cochée).
 */
public record ReceptionConsentRequest(
        UUID pickupAddressId,
        @Size(max = 80) String label,
        @Size(max = 200) String street,
        @Size(max = 200) String extra,
        @Size(max = 20) String postalCode,
        @Size(max = 120) String city,
        @Pattern(regexp = "[A-Za-z]{2}") String country,
        @NotBlank @Size(max = 120) String recipientName,
        @Size(max = 40) String phone,
        @AssertTrue boolean consent
) {

    /** Sans l'adresse, le nom ni le numéro : ce corps peut être cité par un journal. */
    @Override
    public String toString() {
        return "ReceptionConsentRequest[addressBook=" + (pickupAddressId != null) + "]";
    }
}
