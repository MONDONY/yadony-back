package com.yadony.api.tracking.declaration.events;

import com.yadony.api.tracking.declaration.DeclarationStage;
import com.yadony.api.tracking.declaration.DeclarationStatus;

import java.util.UUID;

/**
 * Une déclaration de remise ou de livraison a changé de statut (création comprise). Sert à tracer chaque
 * déclaration et chaque réponse dans la conversation du colis.
 *
 * @param actorId partie à l'origine du changement, nulle pour un changement fait par le système
 */
public record DeclarationChangedEvent(UUID declarationId, UUID bidId, DeclarationStage stage,
                                      DeclarationStatus status, UUID actorId) {
}
