package com.yadony.api.payments.hold;

/**
 * Motif d'un gel des versements d'un voyageur (decision produit) : une suspension ne gele rien.
 *
 * <p>L'ordre de declaration est l'ordre d'affichage quand plusieurs coexistent : le motif
 * principal expose au back-office est le premier present. Un nouveau motif s'ajoute en dernier,
 * et dans la contrainte {@code chk_payout_holds_reason} (V407).
 */
public enum PayoutHoldReason {
    /** Compte banni par un administrateur. Leve par la levee du bannissement. */
    BANNED,
    /** Verification d'identite retiree par un administrateur. Levee par une nouvelle verification. */
    KYC_REVOKED,
    /**
     * Societe sans justificatif (ni numero d'entreprise ni document accepte). Pose a la validation du GP Pro
     * devenu societe, leve par l'acceptation d'un justificatif ou par la perte du badge GP Pro.
     */
    COMPANY_PROOF_MISSING
}
