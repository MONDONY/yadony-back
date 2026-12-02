package com.yadony.api.matching.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Déclaration de remise ou de livraison d'un colis, vue depuis sa fiche ({@code GET /bids/{id}}). Ni photo ni donnée
 * personnelle : de quoi afficher l'état et répondre ({@code POST /tracking/declarations/{id}/respond}).
 *
 * @param stage         {@code HANDOVER} ou {@code DELIVERY}
 * @param status        {@code ASKED}, {@code PENDING}, {@code DENIED}, {@code CONTESTED}, {@code CONFIRMED},
 *                      {@code AUTO_CONFIRMED}, {@code WITHDRAWN} ou {@code SUPERSEDED}
 * @param declaredBy    partie qui déclare (ou à qui la question est posée) : {@code SENDER} ou {@code TRAVELER}
 * @param autoConfirmAt validation d'office (UTC) d'une livraison déclarée ; vide sinon
 */
public record BidDeclarationResponse(UUID id, String stage, String status, String declaredBy,
                                     LocalDateTime autoConfirmAt) {
}
