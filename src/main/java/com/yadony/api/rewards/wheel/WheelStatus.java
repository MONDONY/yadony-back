package com.yadony.api.rewards.wheel;

/** État d'une roue pour une personne, tel que l'app l'affiche. */
public enum WheelStatus {
    /** Éteinte, pays fermé, mineur, ou aucun lot à gagner. */
    CLOSED,
    AGE_REQUIRED, READY, WAITING, MONTHLY_CAP, LOCKED, SUSPENDED
}
