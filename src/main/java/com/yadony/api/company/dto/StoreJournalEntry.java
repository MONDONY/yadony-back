package com.yadony.api.company.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * Une ligne du journal du jour d'un magasin ({@code GET /company/stores/{storeId}/journal}). {@code kind} :
 * {@code APP} (colis Yadony, {@code bidId}) ou {@code EXTERNAL} (hors Yadony, {@code externalParcelId}) ; l'autre
 * identifiant est absent du JSON. {@code step} : type de l'étape ({@code DEPART}, {@code TRANSIT}, {@code STORE_ARRIVAL},
 * {@code ARRIVEE} pour un colis Yadony ; {@code CREATED}, {@code HANDED_TO_TRAVELER}, {@code ARRIVED}, {@code DELIVERED},
 * {@code RETURNED}, {@code CANCELLED} pour un colis hors Yadony), {@code stepLabel} son libellé dans la langue de la
 * requête. {@code actorFirstName} : le prénom de l'auteur du geste seulement, absent si inconnu. Jamais de nom
 * complet, de téléphone ni de montant.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StoreJournalEntry(Instant at, String kind, UUID bidId, UUID externalParcelId, String trackingNumber,
                                String step, String stepLabel, String actorFirstName) {}
