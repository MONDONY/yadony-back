package com.yadony.api.admin.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Déclaration de remise ou de livraison du colis d'un litige, sans photo ni donnée personnelle.
 *
 * @param declaredBy partie qui déclare, ou à qui la question est posée : {@code SENDER} ou {@code TRAVELER} (contrat
 *                   inchangé)
 * @param automatic  vrai quand aucune partie n'a fait cette déclaration : la tâche planifiée l'a créée (question posée,
 *                   escalade sans réponse). {@code declaredBy} n'est alors pas un auteur : l'admin affiche « Relance
 *                   automatique » plutôt que « Déclarée par : Expéditeur » (recette du 01/12, D-6)
 */
public record AdminDisputeDeclarationResponse(
    UUID id, String stage, String declaredBy, String status, String disputeType,
    LocalDateTime createdAt, LocalDateTime respondedAt, LocalDateTime autoConfirmAt,
    boolean automatic
) {}
