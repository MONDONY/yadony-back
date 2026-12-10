package com.yadony.api.ratings;

/** État d'une demande d'avis après livraison. */
public enum RatingRequestStatus {
    /** En attente de l'avis du noteur. */
    PENDING,
    /** Le noteur a donné son avis. */
    DONE,
    /** L'échéance (dernière livraison + 14 jours) est passée sans avis. */
    EXPIRED
}
