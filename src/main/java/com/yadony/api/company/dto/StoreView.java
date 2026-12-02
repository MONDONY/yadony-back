package com.yadony.api.company.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Un magasin tel qu'il est montré aux autres (profil public, fiche colis, trajet). {@code phoneE164} est nul sauf
 * si l'appelant a demandé le téléphone ({@code withPhone}). {@code nextChangeLabel} est nul si le magasin n'ouvre
 * ni ne ferme jamais (aucune plage, ou ouvert en permanence).
 */
public record StoreView(UUID id, String name, String addressLabel, String city, String country,
                        BigDecimal lat, BigDecimal lng, String timezone, JsonNode openingHours,
                        boolean openNow, String nextChangeLabel, String phoneE164) {}
