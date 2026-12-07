package com.yadony.api.company.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.UUID;

/**
 * Réponse de la recherche unique du guichet ({@code GET /company/stores/{storeId}/lookup?q=}). {@code match} :
 * {@code FOUND} (colis de ce magasin), {@code OTHER_STORE} (colis de la même société qui passe par un autre magasin :
 * seulement {@code kind} et {@code otherStoreName}, rien d'autre) ou {@code NOT_FOUND} (inconnu, ou d'une autre
 * société : même réponse, seulement {@code match}). Les champs nuls sont absents du JSON.
 *
 * <p>{@code kind} : {@code APP} (colis Yadony, {@code bidId}) ou {@code EXTERNAL} (hors Yadony, {@code externalParcelId}).
 * {@code side} : {@code DEPARTURE} ou {@code ARRIVAL}, le côté de ce magasin pour ce colis. {@code recipientShortName}
 * seulement côté arrivée. {@code actions} : ce que le guichet peut faire maintenant sur ce colis, parmi
 * {@code RECEIVE} (reçu au magasin de départ, colis Yadony), {@code HAND_OVER} (remis au voyageur),
 * {@code MARK_ARRIVED} (arrivé au magasin d'arrivée), {@code DELIVER_WITH_CODE} (remis au destinataire contre son code,
 * colis Yadony) et {@code DELIVER} (remis au destinataire, colis hors Yadony, sans code) ; vide si rien n'est à faire.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StoreLookupResponse(String match, String kind, UUID bidId, UUID externalParcelId, String trackingNumber,
                                  String status, String side, UUID announcementId, String routeLabel,
                                  String senderShortName, String recipientShortName, String otherStoreName,
                                  List<String> actions) {

    public static final String FOUND = "FOUND";
    public static final String OTHER_STORE = "OTHER_STORE";
    public static final String NOT_FOUND = "NOT_FOUND";

    /** Inconnu ou hors société : {@code {"match": "NOT_FOUND"}} et rien d'autre. */
    public static StoreLookupResponse notFound() {
        return new StoreLookupResponse(NOT_FOUND, null, null, null, null, null, null, null, null, null, null, null,
                null);
    }

    /** Colis de la même société qui passe par un autre magasin : son nom (nul si ce côté n'a pas de magasin). */
    public static StoreLookupResponse otherStore(String kind, String otherStoreName) {
        return new StoreLookupResponse(OTHER_STORE, kind, null, null, null, null, null, null, null, null, null,
                otherStoreName, null);
    }
}
