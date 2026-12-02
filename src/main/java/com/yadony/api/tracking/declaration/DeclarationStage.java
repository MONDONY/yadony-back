package com.yadony.api.tracking.declaration;

/** Étape du colis concernée par une déclaration. */
public enum DeclarationStage {
    /** Remise du colis par l'expéditeur au voyageur. */
    HANDOVER,
    /** Livraison du colis par le voyageur au destinataire. */
    DELIVERY
}
