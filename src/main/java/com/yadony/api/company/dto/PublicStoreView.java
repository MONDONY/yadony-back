package com.yadony.api.company.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Un magasin sur le profil public d'une société : nom, ville, adresse, horaires, ouvert ou fermé. Jamais de
 * téléphone (le champ n'existe pas).
 */
public record PublicStoreView(UUID id, String name, String city, String country, String addressLabel,
                              BigDecimal lat, BigDecimal lng, String timezone, JsonNode openingHours,
                              boolean openNow, String nextChangeLabel) {

    public static PublicStoreView of(StoreView v) {
        return new PublicStoreView(v.id(), v.name(), v.city(), v.country(), v.addressLabel(), v.lat(), v.lng(),
                v.timezone(), v.openingHours(), v.openNow(), v.nextChangeLabel());
    }
}
